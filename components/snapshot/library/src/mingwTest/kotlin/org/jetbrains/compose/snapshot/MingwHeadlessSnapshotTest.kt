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

package org.jetbrains.compose.snapshot

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.roundToInt
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Runnable

class MingwHeadlessSnapshotTest {
    private val engine = SkikoSnapshotEngine()

    private fun testDir(name: String): String {
        val base = SnapshotIo.getEnv("TEMP") ?: SnapshotIo.getEnv("TMP") ?: "."
        val dir = "${base.trimEnd('/', '\\')}/compose-snapshot-mingw-$name"
        SnapshotIo.mkdirs(dir)
        return dir
    }

    private fun pixelAt(image: RgbaImage, x: Int, y: Int): IntArray {
        val off = (y * image.width + x) * 4
        return intArrayOf(
            image.pixels[off].toInt() and 0xFF,
            image.pixels[off + 1].toInt() and 0xFF,
            image.pixels[off + 2].toInt() and 0xFF,
            image.pixels[off + 3].toInt() and 0xFF,
        )
    }

    @Test
    fun snapshotIoWindowsRoundTrip() {
        val dir = testDir("io")
        val textPath = "$dir/nested/hello.txt"
        val pngPath = "$dir/nested/sample.png"

        val t0 = SnapshotIo.monotonicTimeNanos()
        SnapshotIo.writeTextFile(textPath, "hello windows native ✓")
        assertTrue(SnapshotIo.fileExists(textPath))
        assertEquals("hello windows native ✓", SnapshotIo.readTextFile(textPath))

        val pixels = byteArrayOf(
            255.toByte(), 0, 0, 255.toByte(),
            0, 255.toByte(), 0, 255.toByte(),
            0, 0, 255.toByte(), 255.toByte(),
            255.toByte(), 255.toByte(), 0, 255.toByte(),
        )
        val original = RgbaImage(2, 2, pixels)
        val encoded = SnapshotIo.encodePng(original)
        assertTrue(encoded.size > 8)
        assertEquals(0x89.toByte(), encoded[0])
        assertEquals(0x50.toByte(), encoded[1])
        assertEquals(0x4E.toByte(), encoded[2])
        assertEquals(0x47.toByte(), encoded[3])

        SnapshotIo.writeBytesFile(pngPath, encoded)
        val decoded = SnapshotIo.decodePng(SnapshotIo.readBytesFile(pngPath))
        assertEquals(2, decoded.width)
        assertEquals(2, decoded.height)
        assertTrue(original.pixels.contentEquals(decoded.pixels), "PNG codec RGBA round-trip mismatch")

        val t1 = SnapshotIo.monotonicTimeNanos()
        assertTrue(t1 >= t0, "Monotonic clock moved backwards: $t0 -> $t1")
    }

    @Test
    fun snapshotIoWindowsUtf8NonAsciiPathsRoundTrip() {
        val dir = testDir("utf8-path")
        val nestedDir = "$dir/日本語_ćęłń/écran_テスト"
        val textPath = "$nestedDir/résumé_✓.txt"
        val pngPath = "$nestedDir/кадр_🎨.png"

        val payload = "utf8 path round-trip: こんにちは ✓ résumé"
        SnapshotIo.writeTextFile(textPath, payload)
        assertTrue(SnapshotIo.fileExists(textPath), "UTF-8 path file should exist: $textPath")
        assertEquals(payload, SnapshotIo.readTextFile(textPath))

        val original = RgbaImage(
            width = 1,
            height = 1,
            pixels = byteArrayOf(0x12, 0x34, 0x56, 0xFF.toByte()),
        )
        SnapshotIo.writeBytesFile(pngPath, SnapshotIo.encodePng(original))
        assertTrue(SnapshotIo.fileExists(pngPath), "UTF-8 path PNG should exist: $pngPath")
        val decoded = SnapshotIo.decodePng(SnapshotIo.readBytesFile(pngPath))
        assertEquals(1, decoded.width)
        assertEquals(1, decoded.height)
        assertTrue(original.pixels.contentEquals(decoded.pixels))
    }

    @OptIn(ExperimentalAtomicApi::class, ObsoleteWorkersApi::class)
    @Test
    fun headlessDispatcherConcurrentWorkerDispatchOnWindowsNative() {
        val dispatcher = HeadlessCoroutineDispatcher { 0L }
        val counter = AtomicInt(0)
        val finishedWorkers = AtomicInt(0)
        val tasksPerWorker = 500
        val workerCount = 2
        val workers = List(workerCount) { idx -> Worker.start(name = "snapshot-test-worker-$idx") }
        val futures = workers.map { worker ->
            worker.execute(TransferMode.SAFE, { WorkerDispatchCtx(dispatcher, counter, finishedWorkers, tasksPerWorker) }) { ctx ->
                try {
                    repeat(ctx.tasksPerWorker) {
                        ctx.dispatcher.dispatch(EmptyCoroutineContext, Runnable { ctx.counter.addAndFetch(1) })
                    }
                } finally {
                    ctx.finishedWorkers.addAndFetch(1)
                }
            }
        }
        try {
            while (finishedWorkers.load() < workerCount) {
                dispatcher.drain()
            }
            futures.forEach { it.result }
            dispatcher.drain()
        } finally {
            workers.forEach { it.requestTermination(processScheduledJobs = false) }
        }
        assertEquals(workerCount * tasksPerWorker, counter.load())
    }

    @OptIn(ExperimentalAtomicApi::class)
    private class WorkerDispatchCtx(
        val dispatcher: HeadlessCoroutineDispatcher,
        val counter: AtomicInt,
        val finishedWorkers: AtomicInt,
        val tasksPerWorker: Int,
    )

    @Test
    fun rendersDesktopPhoneAndTabletOffscreenWithExactRgba() {
        var topInsetPx = -1
        var bottomInsetPx = -1

        val catalog = snapshotCatalog("MingwApp") {
            screen("bars") {
                content {
                    val density = LocalDensity.current
                    topInsetPx = WindowInsets.statusBars.getTop(density)
                    bottomInsetPx = WindowInsets.navigationBars.getBottom(density)
                    Row(Modifier.fillMaxSize()) {
                        Box(Modifier.weight(1f).fillMaxSize().background(Color(0xFFE02010)))
                        Box(Modifier.weight(1f).fillMaxSize().background(Color(0xFF1040E0)))
                    }
                }
            }
        }

        val devices = listOf(DevicePresets.Desktop, DevicePresets.Pixel9, DevicePresets.AndroidTablet)
        for (device in devices) {
            val outPng = "${testDir("forms")}/${device.id}.png"
            val outcome = SnapshotCli.execute(
                SnapshotArgs.parse(arrayOf("--snap", outPng, "--scene", "bars", "--device", device.id)),
                catalog,
                engine,
            )
            assertEquals(0, outcome.exitCode, outcome.stderr)
            val decoded = SnapshotIo.decodePng(SnapshotIo.readBytesFile(outPng))
            assertEquals(device.widthPx, decoded.width)
            assertEquals(device.heightPx, decoded.height)

            val left = pixelAt(decoded, decoded.width / 4, decoded.height / 2)
            assertTrue(left[0] > 210 && left[2] < 30, "Red channel mismatch on ${device.id}: ${left.contentToString()}")

            val right = pixelAt(decoded, (decoded.width * 3) / 4, decoded.height / 2)
            assertTrue(right[2] > 210 && right[0] < 35, "Blue channel mismatch on ${device.id}: ${right.contentToString()}")

            assertEquals((device.safeArea.top * device.scale).roundToInt(), topInsetPx)
            assertEquals((device.safeArea.bottom * device.scale).roundToInt(), bottomInsetPx)
        }
    }

    @Test
    fun treeRedactionScriptStripPlanReuseAndChromeOnWindowsNative() {
        val dir = testDir("e2e")
        var setupCount = 0
        var count = 0
        var query = ""
        var scrolled = 0

        val catalog = snapshotCatalog("MingwE2E") {
            screen("home") {
                setup { setupCount++ }
                content {
                    var taps by remember { mutableIntStateOf(0) }
                    var input by remember { mutableStateOf("") }
                    val scrollState = rememberScrollState()
                    var tick by remember { mutableIntStateOf(0) }
                    LaunchedEffect(Unit) {
                        while (tick < 60) {
                            withFrameNanos { tick++ }
                        }
                    }
                    count = taps
                    query = input
                    scrolled = scrollState.value

                    val bg = if (isDark) Color(0xFF141418) else Color(0xFFF5F5FA)
                    val rtlDir = LocalLayoutDirection.current
                    Column(Modifier.fillMaxSize().background(bg).testTag("root_${rtlDir.name}")) {
                        Box(
                            Modifier
                                .size(140.dp, 52.dp)
                                .background(Color(0xFF00C853))
                                .testTag("tap_target")
                                .clickable { taps++ }
                        ) {
                            BasicText("Tap $taps")
                        }
                        BasicTextField(
                            value = input,
                            onValueChange = { input = it },
                            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("input_box"),
                        )
                        BasicTextField(
                            value = "topsecret",
                            onValueChange = {},
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("pw_box")
                                .semantics { password() },
                        )
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .height(160.dp)
                                .verticalScroll(scrollState)
                                .testTag("list_box")
                        ) {
                            for (i in 0..25) {
                                BasicText("Item $i", Modifier.height(32.dp).fillMaxWidth())
                            }
                        }
                    }
                }
            }
        }

        // Script + crop + tree + a11y audit
        val scriptPath = "$dir/input.json"
        val cropPath = "$dir/crop.png"
        val treePath = "$dir/tree.json"
        val auditPath = "$dir/audit.json"
        SnapshotIo.writeTextFile(
            scriptPath,
            """
            [
              { "t": 0.05, "type": "tap", "key": "tap_target" },
              { "t": 0.20, "focus_key": "input_box" },
              { "t": 0.30, "type": "type", "text": "hi" },
              { "t": 0.50, "type": "scroll", "key": "list_box", "dy": 200, "dur": 0.1 }
            ]
            """.trimIndent(),
        )
        val scriptOutcome = SnapshotCli.execute(
            SnapshotArgs.parse(
                arrayOf(
                    "--script", scriptPath,
                    "--scene", "home",
                    "--size", "400x420",
                    "--crop", "tap_target",
                    "--snap", cropPath,
                    "--tree", treePath,
                    "--a11y-audit", auditPath,
                )
            ),
            catalog,
            engine,
        )
        assertEquals(0, scriptOutcome.exitCode, scriptOutcome.stderr)
        assertEquals(1, count)
        assertEquals("hi", query)
        assertTrue(scrolled > 0, "Expected vertical scroll offset > 0, got $scrolled")
        val treeText = SnapshotIo.readTextFile(treePath)
        assertTrue(treeText.contains("\"isPassword\": true"))
        assertFalse(treeText.contains("topsecret"), "Password leaked into tree JSON!")

        // Plan reuse across forward timestamps
        setupCount = 0
        val planPath = "$dir/plan.json"
        val f0 = "$dir/f0.png".replace('\\', '/')
        val f1 = "$dir/f1.png".replace('\\', '/')
        SnapshotIo.writeTextFile(
            planPath,
            """[{"scene":"home","size":"300x300","at":[0.0,0.2],"out":["$f0","$f1"]}]""",
        )
        val planOutcome = SnapshotCli.execute(SnapshotArgs.parse(arrayOf("--plan", planPath)), catalog, engine)
        assertEquals(0, planOutcome.exitCode, planOutcome.stderr)
        assertEquals(1, setupCount, "Expected single-host reuse in --plan batch")

        // Chrome overlay
        val plain = engine.renderShot(
            catalog,
            ResolvedShot.fromSingleArgs(SnapshotArgs.parse(arrayOf("--scene", "home", "--device", "pixel-9")), catalog),
        ).image
        val chrome = engine.renderShot(
            catalog,
            ResolvedShot.fromSingleArgs(
                SnapshotArgs.parse(arrayOf("--scene", "home", "--device", "pixel-9", "--chrome")),
                catalog,
            ),
        ).image
        assertTrue(diffImages(plain, chrome).diffPixels > 100)
    }
}
