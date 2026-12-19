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

package org.jetbrains.compose.snapshot.cli

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.jetbrains.compose.snapshot.AccessibilityPreferences
import org.jetbrains.compose.snapshot.JsonParser
import org.jetbrains.compose.snapshot.PixelRect
import org.jetbrains.compose.snapshot.RgbaImage
import org.jetbrains.compose.snapshot.ScriptEvent
import org.jetbrains.compose.snapshot.SemanticsNodeSnapshot
import org.jetbrains.compose.snapshot.SemanticsTreeSnapshot
import org.jetbrains.compose.snapshot.SnapshotInsetsDp
import org.jetbrains.compose.snapshot.SnapshotIo
import org.jetbrains.compose.snapshot.inspect.InspectCoordinator
import org.jetbrains.compose.snapshot.inspect.LiveInspectTarget
import org.jetbrains.compose.snapshot.inspect.PROTOCOL_NAME
import org.jetbrains.compose.snapshot.snapshotCatalog

class SnapshotCliToolTest {

    @Test
    fun inspectClientRoundTripsOverLoopbackTcp() {
        val catalog = snapshotCatalog("CliDemo") {
            screen("landing") { content {} }
        }
        val coordinator = InspectCoordinator(appName = "CliDemo", catalog = catalog)
        coordinator.registerWindow(DummyTarget())
        coordinator.startServer("127.0.0.1:0").use { server ->
            InspectClient.connect(server.endpoint).use { client ->
                val hello = client.call("hello")
                assertEquals(PROTOCOL_NAME, hello["protocol"]?.asStringOrNull())
                assertEquals("CliDemo", hello["appName"]?.asStringOrNull())
                assertEquals("tcp-loopback", hello["transport"]?.asStringOrNull())

                val windows = client.call("windows")
                assertEquals(1, windows["count"]?.asIntOrNull())
            }

            // Also verify full CLI command dispatch over the live socket.
            val (code, out, err) = execCli("inspect", "--socket", server.endpoint, "--compact", "screens")
            assertEquals(0, code, "stderr: $err")
            val screensJson = JsonParser.parse(out.trim())
            assertEquals(1, screensJson["screens"]?.asArrayOrNull()?.items?.size)
        }
    }

    @Test
    fun devicesDiffAndStripCommandsWorkEndToEnd() {
        // devices --json
        val (devCode, devOut, devErr) = execCli("devices", "--json")
        assertEquals(0, devCode, "stderr: $devErr")
        val devices = JsonParser.parse(devOut).asArrayOrNull()
        assertTrue((devices?.items?.size ?: 0) >= 10)

        val tempDir = Files.createTempDirectory("compose-snapshot-cli-test")
        try {
            val basePng = tempDir.resolve("base.png").toString()
            val samePng = tempDir.resolve("same.png").toString()
            val changedPng = tempDir.resolve("changed.png").toString()
            val diffPng = tempDir.resolve("diff.png").toString()
            val stripPng = tempDir.resolve("strip.png").toString()

            val imgA = solidImage(16, 12, 40, 80, 120)
            val imgB = solidImage(16, 12, 220, 40, 40)
            SnapshotIo.writeBytesFile(basePng, SnapshotIo.encodePng(imgA))
            SnapshotIo.writeBytesFile(samePng, SnapshotIo.encodePng(imgA))
            SnapshotIo.writeBytesFile(changedPng, SnapshotIo.encodePng(imgB))

            // diff matching images -> exit 0
            val (sameCode, sameOut, sameErr) = execCli("diff", basePng, samePng, "--json")
            assertEquals(0, sameCode, "stderr: $sameErr")
            assertEquals(true, JsonParser.parse(sameOut)["passed"]?.asBoolOrNull())

            // diff different images -> exit 1 + writes diff PNG
            val (diffCode, diffOut, _) = execCli("diff", basePng, changedPng, "--out", diffPng, "--threshold", "0.5", "--json")
            assertEquals(1, diffCode)
            assertEquals(false, JsonParser.parse(diffOut)["passed"]?.asBoolOrNull())
            assertTrue(SnapshotIo.fileExists(diffPng))

            // strip 2 images -> 36x12 (16 + 4 + 16)
            val (stripCode, stripOut, stripErr) = execCli("strip", basePng, changedPng, "--out", stripPng, "--cols", "2", "--gap", "4")
            assertEquals(0, stripCode, "stderr: $stripErr")
            assertTrue(stripOut.contains("36x12"))
            val decodedStrip = SnapshotIo.decodePng(SnapshotIo.readBytesFile(stripPng))
            assertEquals(36, decodedStrip.width)
            assertEquals(12, decodedStrip.height)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun bufferedClientReadsLargeResponseOverMultipleChunks() {
        val largeText = "A".repeat(120_000)
        val coordinator = InspectCoordinator(appName = "LargeRespDemo")
        coordinator.registerWindow(DummyTarget(nodeText = largeText))
        coordinator.startServer("127.0.0.1:0").use { server ->
            InspectClient.connect(server.endpoint).use { client ->
                val tree1 = client.call("tree")
                val node1 = tree1["tree"]?.get("nodes")?.asArrayOrNull()?.items?.firstOrNull()
                assertEquals(largeText, node1?.get("text")?.asStringOrNull())

                // Second call confirms buffered reader preserves stream framing across calls.
                val windows = client.call("windows")
                assertEquals(1, windows["count"]?.asIntOrNull())

                val tree2 = client.call("tree")
                val node2 = tree2["tree"]?.get("nodes")?.asArrayOrNull()?.items?.firstOrNull()
                assertEquals(largeText.length, node2?.get("text")?.asStringOrNull()?.length)
            }
        }
    }

    @Test
    fun windowResizeAndAppearanceCliSubcommandsWorkEndToEnd() {
        val target = DummyTarget()
        val coordinator = InspectCoordinator(appName = "CliResizeDemo")
        coordinator.registerWindow(target)
        coordinator.startServer("127.0.0.1:0").use { server ->
            val (resizeCode, resizeOut, resizeErr) = execCli(
                "inspect",
                "--socket=${server.endpoint}",
                "--compact",
                "window.resize",
                "--width=640",
                "--height=480",
            )
            assertEquals(0, resizeCode, "stderr: $resizeErr")
            val resizeJson = JsonParser.parse(resizeOut.trim())
            assertEquals(true, resizeJson["ok"]?.asBoolOrNull())
            assertEquals(640f, target.widthDp)
            assertEquals(480f, target.heightDp)

            val (posCode, _, posErr) = execCli(
                "inspect",
                "--socket",
                server.endpoint,
                "window.resize",
                "800",
                "600",
            )
            assertEquals(0, posCode, "stderr: $posErr")
            assertEquals(800f, target.widthDp)
            assertEquals(600f, target.heightDp)

            val (appCode, appOut, appErr) = execCli(
                "inspect",
                "--socket",
                server.endpoint,
                "--compact",
                "window.appearance",
                "--light",
                "--font-scale=1.25",
                "--reduce-motion",
            )
            assertEquals(0, appCode, "stderr: $appErr")
            val appJson = JsonParser.parse(appOut.trim())
            assertEquals(true, appJson["ok"]?.asBoolOrNull())
            assertEquals(false, target.isDark)
            assertEquals(1.25f, target.fontScale)
            assertTrue(target.reduceMotion)

            // Per-subcommand help works without --socket.
            val (helpCode, helpOut, helpErr) = execCli("inspect", "tree", "--help")
            assertEquals(0, helpCode, "stderr: $helpErr")
            assertTrue(helpOut.contains("tree"))
        }
    }

    @Test
    fun invalidSocketAndMalformedTcpEndpointReturnExitCodeTwo() {
        val badSockets = listOf(
            "tcp:127.0.0.1:0",
            "0.0.0.0:9222",
            "example.com:9222",
            "127.0.0.1:080",
            "127.0.0.1:9222\n",
        )
        for (bad in badSockets) {
            val (code, _, err) = execCli("inspect", "--socket", bad, "hello")
            assertEquals(2, code, "expected exit code 2 for socket '$bad', stderr: $err")
        }

        // Options after subcommand are not consumed as inspect-level --socket.
        val (lateOptCode, _, _) = execCli("inspect", "call", "hello", "--socket", "bogus")
        assertEquals(2, lateOptCode)

        // Mutually exclusive flags fail with usage exit code 2.
        val (actionConflictCode, _, _) = execCli(
            "inspect", "--socket", "127.0.0.1:1", "action", "--node-id", "1", "--key", "btn", "click"
        )
        assertEquals(2, actionConflictCode)

        val (snapConflictCode, _, _) = execCli(
            "inspect", "--socket", "127.0.0.1:1", "snap", "--key", "btn", "--rect", "0,0,10,10", "--inline"
        )
        assertEquals(2, snapConflictCode)
    }

    private fun execCli(vararg args: String): Triple<Int, String, String> {
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val code = runCli(
            args = arrayOf(*args),
            stdout = PrintStream(outBuf, true, Charsets.UTF_8),
            stderr = PrintStream(errBuf, true, Charsets.UTF_8),
        )
        return Triple(code, outBuf.toString(Charsets.UTF_8), errBuf.toString(Charsets.UTF_8))
    }

    private fun solidImage(w: Int, h: Int, r: Int, g: Int, b: Int): RgbaImage {
        val px = ByteArray(w * h * 4)
        var i = 0
        while (i < px.size) {
            px[i] = r.toByte()
            px[i + 1] = g.toByte()
            px[i + 2] = b.toByte()
            px[i + 3] = 255.toByte()
            i += 4
        }
        return RgbaImage(w, h, px)
    }

    private class DummyTarget(private val nodeText: String? = null) : LiveInspectTarget {
        override val windowKey: String = "main"
        override var widthDp: Float = 320f
        override var heightDp: Float = 240f
        override val scale: Float = 1f
        override var isDark: Boolean = true
        override val presentedFrame: Long = 1L
        override val isIdle: Boolean = true
        var fontScale: Float = 1f
        var reduceMotion: Boolean = false

        override fun captureSemanticsTree(): SemanticsTreeSnapshot = SemanticsTreeSnapshot(
            virtualTimeSeconds = 0.0,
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
            nodes = listOf(
                SemanticsNodeSnapshot(
                    id = 1,
                    path = "root",
                    testTag = "root",
                    role = null,
                    boundsDp = listOf(0.0, 0.0, widthDp.toDouble(), heightDp.toDouble()),
                    boundsPx = listOf(0, 0, widthDp.toInt(), heightDp.toInt()),
                    text = nodeText,
                    editableText = null,
                    contentDescription = null,
                    stateDescription = null,
                    focused = false,
                    enabled = true,
                    selected = null,
                    toggleableState = null,
                    clickable = false,
                    scrollable = false,
                    isPassword = false,
                    isHidden = false,
                    actions = emptyList(),
                    clipped = false,
                    outOfBounds = false,
                    childrenIds = emptyList(),
                )
            ),
            warnings = emptyList(),
        )

        override fun captureRgba(cropPx: PixelRect?): RgbaImage =
            RgbaImage(cropPx?.width ?: 16, cropPx?.height ?: 16, ByteArray((cropPx?.width ?: 16) * (cropPx?.height ?: 16) * 4))

        override fun dispatchScriptEvents(events: List<ScriptEvent>): Int = events.size
        override fun performSemanticAction(nodeId: Int?, key: String?, action: String, text: String?): Boolean = true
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
        override fun setClockMode(virtual: Boolean): Boolean = true
        override fun advanceVirtualClock(seconds: Double): Boolean = true
        override fun requestQuit() = Unit
    }
}
