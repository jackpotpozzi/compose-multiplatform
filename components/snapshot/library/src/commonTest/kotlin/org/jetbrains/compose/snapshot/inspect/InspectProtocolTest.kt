/*
 * Copyright 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.jetbrains.compose.snapshot.inspect

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.compose.snapshot.AccessibilityPreferences
import org.jetbrains.compose.snapshot.JsonParser
import org.jetbrains.compose.snapshot.JsonValue
import org.jetbrains.compose.snapshot.PixelRect
import org.jetbrains.compose.snapshot.RgbaImage
import org.jetbrains.compose.snapshot.ScriptEvent
import org.jetbrains.compose.snapshot.SemanticsNodeSnapshot
import org.jetbrains.compose.snapshot.SemanticsTreeSnapshot
import org.jetbrains.compose.snapshot.SnapshotInsetsDp
import org.jetbrains.compose.snapshot.SnapshotIo
import org.jetbrains.compose.snapshot.snapshotCatalog

class InspectProtocolTest {

    @Test
    fun parseRequestLineHandlesEmptyErrorsAndNotifications() {
        assertEquals(InspectParseOutcome.Empty, parseRequestLine("   \t  "))

        val badJson = parseRequestLine("{not json") as InspectParseOutcome.Error
        assertEquals(ERR_PARSE, badJson.code)
        assertNotNull(badJson.responseJson)

        val batch = parseRequestLine("[{}]") as InspectParseOutcome.Error
        assertEquals(ERR_INVALID_REQUEST, batch.code)

        val badVersion = parseRequestLine("""{"jsonrpc":"1.0","id":1,"method":"hello"}""") as InspectParseOutcome.Error
        assertEquals(ERR_INVALID_REQUEST, badVersion.code)

        val badId = parseRequestLine("""{"jsonrpc":"2.0","id":{},"method":"hello"}""") as InspectParseOutcome.Error
        assertEquals(ERR_INVALID_REQUEST, badId.code)

        val unknown = parseRequestLine("""{"jsonrpc":"2.0","id":7,"method":"nope"}""") as InspectParseOutcome.Error
        assertEquals(ERR_METHOD_NOT_FOUND, unknown.code)
        assertNotNull(unknown.responseJson)

        val unknownNotif = parseRequestLine("""{"jsonrpc":"2.0","method":"nope"}""") as InspectParseOutcome.Error
        assertEquals(ERR_METHOD_NOT_FOUND, unknownNotif.code)
        assertNull(unknownNotif.responseJson)

        val badParams = parseRequestLine("""{"jsonrpc":"2.0","id":2,"method":"tree","params":[]}""") as InspectParseOutcome.Error
        assertEquals(ERR_INVALID_PARAMS, badParams.code)

        val ok = parseRequestLine("""{"jsonrpc":"2.0","id":"abc","method":"hello"}""") as InspectParseOutcome.Request
        assertEquals("hello", ok.method)
        assertEquals(JsonValue.JsonString("abc"), ok.id)
    }

    @Test
    fun windowsPipeNormalizationEnforcesSecurityRules() {
        assertEquals("""\\.\pipe\compose-inspect""", normalizeWindowsPipeName("""\\.\pipe\compose-inspect"""))
        assertEquals("""\\.\pipe\sub\pipe1""", normalizeWindowsPipeName("""//./PIPE/sub/pipe1"""))

        assertFailsWith<IllegalArgumentException> { normalizeWindowsPipeName("") }
        assertFailsWith<IllegalArgumentException> { normalizeWindowsPipeName("""\\server\pipe\remote""") }
        assertFailsWith<IllegalArgumentException> { normalizeWindowsPipeName("""C:\tmp\inspect.sock""") }
        assertFailsWith<IllegalArgumentException> { normalizeWindowsPipeName("""\\.\pipe\""") }
        assertFailsWith<IllegalArgumentException> { normalizeWindowsPipeName("""\\.\pipe\a\..\b""") }
        assertFailsWith<IllegalArgumentException> { normalizeWindowsPipeName("""\\.\pipe\a\\b""") }
        assertFailsWith<IllegalArgumentException> { normalizeWindowsPipeName("\\\\.\\pipe\\bad\u0000name") }
        assertFailsWith<IllegalArgumentException> { normalizeWindowsPipeName("\\\\.\\pipe\\bad\nname") }
        assertFailsWith<IllegalArgumentException> {
            normalizeWindowsPipeName("""\\.\pipe\""" + "a".repeat(MAX_WINDOWS_PIPE_UNITS))
        }
    }

    @Test
    fun loopbackTcpParserRejectsNonLoopbackHosts() {
        assertEquals(
            LoopbackTcpEndpoint("127.0.0.1", 9222, isIpv6 = false),
            parseLoopbackTcpEndpoint("tcp://127.0.0.1:9222"),
        )
        assertEquals(
            LoopbackTcpEndpoint("::1", 0, isIpv6 = true),
            parseLoopbackTcpEndpoint("[::1]:0"),
        )
        assertNull(parseLoopbackTcpEndpoint("/tmp/compose.sock"))
        assertFailsWith<IllegalArgumentException> { parseLoopbackTcpEndpoint("tcp://0.0.0.0:9222") }
        assertFailsWith<IllegalArgumentException> { parseLoopbackTcpEndpoint("127.0.0.1:99999") }
        assertFailsWith<IllegalArgumentException> { parseLoopbackTcpEndpoint("localhost:9222") }
    }

    @Test
    fun coordinatorHandlesAllMethodsAndRevisionFencing() {
        val catalog = snapshotCatalog("DemoApp") {
            screen("home") { content {} }
            screen("settings") { content {} }
        }
        val target = FakeInspectTarget("main")
        val coordinator = InspectCoordinator(
            appName = "DemoApp",
            catalog = catalog,
            transportLabel = "test",
            onWaitPauseMs = {},
        )
        coordinator.registerWindow(target)

        // hello
        val hello = callOk(coordinator, """{"jsonrpc":"2.0","id":1,"method":"hello"}""")
        assertEquals(PROTOCOL_NAME, hello["protocol"]?.asStringOrNull())
        assertEquals(PROTOCOL_VERSION, hello["version"]?.asIntOrNull())
        assertEquals("DemoApp", hello["appName"]?.asStringOrNull())
        assertEquals(2, hello["screenCount"]?.asIntOrNull())
        assertEquals(SUPPORTED_METHODS.size, hello["methods"]?.asArrayOrNull()?.items?.size)

        // windows & screens
        val windows = callOk(coordinator, """{"jsonrpc":"2.0","id":2,"method":"windows"}""")
        assertEquals(1, windows["count"]?.asIntOrNull())
        val screens = callOk(coordinator, """{"jsonrpc":"2.0","id":3,"method":"screens"}""")
        assertEquals(2, screens["screens"]?.asArrayOrNull()?.items?.size)

        // tree (revision 0 -> 1)
        val tree1 = callOk(coordinator, """{"jsonrpc":"2.0","id":4,"method":"tree"}""")
        assertEquals(1L, tree1["revision"]?.asLongOrNull())

        // tree.diff after changing button label (revision 1 -> 2)
        target.buttonText = "Pause"
        val diff = callOk(coordinator, """{"jsonrpc":"2.0","id":5,"method":"tree.diff"}""")
        assertEquals(2L, diff["revision"]?.asLongOrNull())
        assertEquals(true, diff["hasPrevious"]?.asBoolOrNull())
        assertEquals(1, diff["counts"]?.get("changed")?.asIntOrNull())

        // a11y.audit
        val audit = callOk(
            coordinator,
            """{"jsonrpc":"2.0","id":6,"method":"a11y.audit","params":{"minTargetDp":48,"disabledRules":["touch-target-size"]}}"""
        )
        assertEquals(true, audit["passed"]?.asBoolOrNull())

        // find
        val find = callOk(
            coordinator,
            """{"jsonrpc":"2.0","id":7,"method":"find","params":{"role":"Button","key":"play_btn","clickableOnly":true}}"""
        )
        assertEquals(1, find["count"]?.asIntOrNull())

        // snap inline with key crop
        val snapInline = callOk(
            coordinator,
            """{"jsonrpc":"2.0","id":8,"method":"snap","params":{"key":"play_btn","inline":true}}"""
        )
        assertEquals(120, snapInline["width"]?.asIntOrNull())
        assertEquals(48, snapInline["height"]?.asIntOrNull())
        assertTrue(snapInline["pngBase64"]?.asStringOrNull()?.isNotEmpty() == true)

        // snap with rect crop (inline)
        val snapRect = callOk(
            coordinator,
            """{"jsonrpc":"2.0","id":9,"method":"snap","params":{"rect":[10,20,40,30],"inline":true}}"""
        )
        assertEquals(40, snapRect["width"]?.asIntOrNull())
        assertEquals(30, snapRect["height"]?.asIntOrNull())

        // input
        val input = callOk(
            coordinator,
            """{"jsonrpc":"2.0","id":10,"method":"input","params":{"events":[{"type":"tap","key":"play_btn"}]}}"""
        )
        assertTrue((input["dispatched"]?.asIntOrNull() ?: 0) > 0)

        // action stale revision fencing -> ERR_STALE_REVISION (input bumped revision to 3)
        val staleErr = callErr(
            coordinator,
            """{"jsonrpc":"2.0","id":11,"method":"action","params":{"revision":2,"key":"play_btn","action":"click"}}"""
        )
        assertEquals(ERR_STALE_REVISION, staleErr["code"]?.asIntOrNull())

        // action matching revision (3 after input) -> ok
        val actionOk = callOk(
            coordinator,
            """{"jsonrpc":"2.0","id":12,"method":"action","params":{"revision":3,"key":"play_btn","action":"click"}}"""
        )
        assertEquals(true, actionOk["ok"]?.asBoolOrNull())

        // action revision 0 bypasses fence
        val actionZero = callOk(
            coordinator,
            """{"jsonrpc":"2.0","id":13,"method":"action","params":{"revision":0,"key":"play_btn","action":"click"}}"""
        )
        assertEquals(true, actionZero["ok"]?.asBoolOrNull())

        // wait (satisfied immediately)
        val waitOk = callOk(
            coordinator,
            """{"jsonrpc":"2.0","id":14,"method":"wait","params":{"key":"play_btn","text":"Pause","idle":true,"frame":1,"timeout":0.1}}"""
        )
        assertEquals(true, waitOk["ok"]?.asBoolOrNull())

        // wait (timeout)
        val waitErr = callErr(
            coordinator,
            """{"jsonrpc":"2.0","id":15,"method":"wait","params":{"key":"does_not_exist","timeout":0.0}}"""
        )
        assertEquals(ERR_TIMEOUT, waitErr["code"]?.asIntOrNull())

        // clock: advancing in wall mode fails
        val clockErr = callErr(
            coordinator,
            """{"jsonrpc":"2.0","id":16,"method":"clock","params":{"advance":0.5}}"""
        )
        assertEquals(ERR_CLOCK, clockErr["code"]?.asIntOrNull())

        val clockVirtual = callOk(
            coordinator,
            """{"jsonrpc":"2.0","id":17,"method":"clock","params":{"mode":"virtual","advance":1.5}}"""
        )
        assertEquals("virtual", clockVirtual["mode"]?.asStringOrNull())
        assertEquals(1.5, target.totalAdvancedSeconds)

        // window.resize
        val resize = callOk(
            coordinator,
            """{"jsonrpc":"2.0","id":18,"method":"window.resize","params":{"width":800,"height":600}}"""
        )
        assertEquals(true, resize["ok"]?.asBoolOrNull())
        assertEquals(800f, target.widthDp)
        assertEquals(600f, target.heightDp)

        // window.appearance
        val appearance = callOk(
            coordinator,
            """{"jsonrpc":"2.0","id":19,"method":"window.appearance","params":{"dark":false,"fontScale":1.25,"reduceMotion":true}}"""
        )
        assertEquals(false, appearance["isDark"]?.asBoolOrNull())
        assertEquals(1.25f, target.fontScale)
        assertTrue(target.reduceMotion)

        // quit
        val quit = callOk(coordinator, """{"jsonrpc":"2.0","id":20,"method":"quit"}""")
        assertEquals(true, quit["quitting"]?.asBoolOrNull())
        assertTrue(target.quitRequested)
        assertTrue(coordinator.isShutdownRequested)

        // Post-shutdown requests return ERR_SHUTDOWN (except hello/windows)
        val afterShutdown = callErr(coordinator, """{"jsonrpc":"2.0","id":21,"method":"tree"}""")
        assertEquals(ERR_SHUTDOWN, afterShutdown["code"]?.asIntOrNull())
    }

    @Test
    fun base64EncodesStandardVectors() {
        assertEquals("", encodeBase64(ByteArray(0)))
        assertEquals("Zg==", encodeBase64("f".encodeToByteArray()))
        assertEquals("Zm8=", encodeBase64("fo".encodeToByteArray()))
        assertEquals("Zm9v", encodeBase64("foo".encodeToByteArray()))
        assertEquals("Zm9vYmFy", encodeBase64("foobar".encodeToByteArray()))
    }

    private fun callOk(coordinator: InspectCoordinator, request: String): JsonValue {
        val raw = assertNotNull(coordinator.handleLine(request))
        val obj = JsonParser.parse(raw).asObjectOrNull() ?: error("expected JSON object: $raw")
        assertNull(obj["error"], "unexpected RPC error: $raw")
        return assertNotNull(obj["result"], "missing result: $raw")
    }

    private fun callErr(coordinator: InspectCoordinator, request: String): JsonValue {
        val raw = assertNotNull(coordinator.handleLine(request))
        val obj = JsonParser.parse(raw).asObjectOrNull() ?: error("expected JSON object: $raw")
        return assertNotNull(obj["error"], "expected RPC error: $raw")
    }

    private class FakeInspectTarget(override val windowKey: String) : LiveInspectTarget {
        override var widthDp: Float = 400f
        override var heightDp: Float = 300f
        override val scale: Float = 1f
        override var isDark: Boolean = true
        override var presentedFrame: Long = 3L
        override val isIdle: Boolean = true

        var buttonText: String = "Play"
        var fontScale: Float = 1f
        var reduceMotion: Boolean = false
        var virtualClock: Boolean = false
        var totalAdvancedSeconds: Double = 0.0
        var quitRequested: Boolean = false
        val dispatchedEvents = mutableListOf<ScriptEvent>()
        val actions = mutableListOf<String>()

        override fun captureSemanticsTree(): SemanticsTreeSnapshot {
            val btn = SemanticsNodeSnapshot(
                id = 2,
                path = "root/play_btn",
                testTag = "play_btn",
                role = "Button",
                boundsDp = listOf(10.0, 20.0, 120.0, 48.0),
                boundsPx = listOf(10, 20, 120, 48),
                text = buttonText,
                editableText = null,
                contentDescription = buttonText,
                stateDescription = null,
                focused = false,
                enabled = true,
                selected = null,
                toggleableState = null,
                clickable = true,
                scrollable = false,
                isPassword = false,
                isHidden = false,
                actions = listOf("onClick"),
                clipped = false,
                outOfBounds = false,
                childrenIds = emptyList(),
            )
            return SemanticsTreeSnapshot(
                virtualTimeSeconds = totalAdvancedSeconds,
                viewportDp = listOf(widthDp.toDouble(), heightDp.toDouble()),
                viewportPx = listOf(widthDp.toInt(), heightDp.toInt()),
                scale = scale,
                fontScale = fontScale,
                deviceId = "desktop",
                formFactor = "Desktop",
                theme = if (isDark) "dark" else "light",
                isDark = isDark,
                layoutDirection = "Ltr",
                safeAreaDp = SnapshotInsetsDp.Zero,
                keyboardInsetDp = 0f,
                prefer = AccessibilityPreferences(reduceMotion = reduceMotion),
                nodes = listOf(btn),
                warnings = emptyList(),
            )
        }

        override fun captureRgba(cropPx: PixelRect?): RgbaImage {
            val w = cropPx?.width ?: widthDp.toInt()
            val h = cropPx?.height ?: heightDp.toInt()
            val px = ByteArray(w * h * 4) { idx -> if (idx % 4 == 3) 255.toByte() else 64.toByte() }
            return RgbaImage(w, h, px)
        }

        override fun dispatchScriptEvents(events: List<ScriptEvent>): Int {
            dispatchedEvents.addAll(events)
            return events.size
        }

        override fun performSemanticAction(nodeId: Int?, key: String?, action: String, text: String?): Boolean {
            actions.add("${key ?: nodeId}:$action")
            return true
        }

        override fun resize(widthDp: Float, heightDp: Float): Boolean {
            this.widthDp = widthDp
            this.heightDp = heightDp
            return true
        }

        override fun setAppearance(dark: Boolean?, fontScale: Float?, reduceMotion: Boolean?): Boolean {
            if (dark != null) this.isDark = dark
            if (fontScale != null) this.fontScale = fontScale
            if (reduceMotion != null) this.reduceMotion = reduceMotion
            return true
        }

        override fun setClockMode(virtual: Boolean): Boolean {
            virtualClock = virtual
            return true
        }

        override fun advanceVirtualClock(seconds: Double): Boolean {
            if (!virtualClock) return false
            totalAdvancedSeconds += seconds
            presentedFrame += 1L
            return true
        }

        override fun requestQuit() {
            quitRequested = true
        }
    }
}
