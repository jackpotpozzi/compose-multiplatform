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

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.delay
import org.junit.Test

class SkikoHeadlessSnapshotTest {
    private val engine = SkikoSnapshotEngine()

    private fun tempDir(prefix: String): String =
        Files.createTempDirectory(prefix).toFile().absolutePath

    private fun pixelAt(image: RgbaImage, x: Int, y: Int): IntArray {
        val off = (y * image.width + x) * 4
        return intArrayOf(
            image.pixels[off].toInt() and 0xFF,
            image.pixels[off + 1].toInt() and 0xFF,
            image.pixels[off + 2].toInt() and 0xFF,
            image.pixels[off + 3].toInt() and 0xFF,
        )
    }

    private fun luma(rgba: IntArray): Double = 0.299 * rgba[0] + 0.587 * rgba[1] + 0.114 * rgba[2]

    @Test
    fun desktopPhoneAndTabletRenderWithExactRgbaAndInsets() {
        var lastStatusTopPx = -1
        var lastNavBottomPx = -1
        var lastImeBottomPx = -1

        val catalog = snapshotCatalog("TestApp") {
            screen("palette") {
                content {
                    val density = LocalDensity.current
                    lastStatusTopPx = WindowInsets.statusBars.getTop(density)
                    lastNavBottomPx = WindowInsets.navigationBars.getBottom(density)
                    lastImeBottomPx = WindowInsets.ime.getBottom(density)
                    Row(Modifier.fillMaxSize()) {
                        Box(Modifier.weight(1f).fillMaxSize().background(Color(0xFFE02010)))
                        Box(Modifier.weight(1f).fillMaxSize().background(Color(0xFF1040E0)))
                    }
                }
            }
        }

        val devices = listOf(
            DevicePresets.Desktop to 0f,
            DevicePresets.Pixel9 to 280f,
            DevicePresets.AndroidTablet to 0f,
        )

        for ((device, kbDp) in devices) {
            val dir = tempDir("snap-form-${device.id}-")
            val outPng = "$dir/frame.png"
            val args = SnapshotArgs.parse(
                arrayOf(
                    "--snap", outPng,
                    "--scene", "palette",
                    "--device", device.id,
                    "--keyboard-inset", kbDp.toString(),
                )
            )
            val outcome = SnapshotCli.execute(args, catalog, engine)
            assertEquals(0, outcome.exitCode, outcome.stderr)
            assertTrue(SnapshotIo.fileExists(outPng), "PNG missing for ${device.id}")

            val decoded = SnapshotIo.decodePng(SnapshotIo.readBytesFile(outPng))
            assertEquals(device.widthPx, decoded.width)
            assertEquals(device.heightPx, decoded.height)

            // Verify canonical RGBA order (no BGRA channel swap).
            val leftPx = pixelAt(decoded, decoded.width / 4, decoded.height / 2)
            assertTrue(leftPx[0] > 210 && leftPx[1] < 45 && leftPx[2] < 30 && leftPx[3] == 255,
                "Expected red on left for ${device.id}, got ${leftPx.contentToString()}")

            val rightPx = pixelAt(decoded, (decoded.width * 3) / 4, decoded.height / 2)
            assertTrue(rightPx[2] > 210 && rightPx[0] < 35 && rightPx[3] == 255,
                "Expected blue on right for ${device.id}, got ${rightPx.contentToString()}")

            val expectedTop = (device.safeArea.top * device.scale).roundToInt()
            val expectedBottom = (device.safeArea.bottom * device.scale).roundToInt()
            val expectedIme = (kbDp * device.scale).roundToInt()
            assertEquals(expectedTop, lastStatusTopPx, "statusBars top mismatch on ${device.id}")
            assertEquals(expectedBottom, lastNavBottomPx, "navigationBars bottom mismatch on ${device.id}")
            assertEquals(expectedIme, lastImeBottomPx, "ime bottom mismatch on ${device.id}")
        }
    }

    @Test
    fun darkLightAndRtlRecomposeCorrectly() {
        val catalog = snapshotCatalog("ThemeRtlApp") {
            screen("layout") {
                content {
                    val scheme = if (isDark) darkColorScheme(background = Color(0xFF101014))
                    else lightColorScheme(background = Color(0xFFF6F6FA))
                    val dir = LocalLayoutDirection.current
                    MaterialTheme(colorScheme = scheme) {
                        Column(
                            Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.background)
                                .testTag("root_${dir.name}")
                        ) {
                            Row(Modifier.fillMaxWidth().height(100.dp)) {
                                Box(Modifier.size(100.dp).background(Color(0xFFFF0000)))
                                Box(Modifier.size(100.dp).background(Color(0xFF0000FF)))
                            }
                        }
                    }
                }
            }
        }

        val darkShot = ResolvedShot.fromSingleArgs(
            SnapshotArgs.parse(arrayOf("--scene", "layout", "--size", "400x200", "--theme", "dark")),
            catalog,
        )
        val lightShot = ResolvedShot.fromSingleArgs(
            SnapshotArgs.parse(arrayOf("--scene", "layout", "--size", "400x200", "--theme", "light")),
            catalog,
        )
        val rtlShot = ResolvedShot.fromSingleArgs(
            SnapshotArgs.parse(arrayOf("--scene", "layout", "--size", "400x200", "--theme", "dark", "--rtl")),
            catalog,
        )

        val darkImg = engine.renderShot(catalog, darkShot).image
        val lightImg = engine.renderShot(catalog, lightShot).image
        val rtlOut = engine.renderShot(catalog, rtlShot)
        val rtlImg = rtlOut.image

        assertTrue(luma(pixelAt(darkImg, 350, 150)) < 50.0, "Dark theme bg should be dark")
        assertTrue(luma(pixelAt(lightImg, 350, 150)) > 200.0, "Light theme bg should be light")

        // In LTR, red is at x=50; in RTL, red moves to x=350.
        val ltrLeft = pixelAt(darkImg, 50, 50)
        assertTrue(ltrLeft[0] > 220 && ltrLeft[2] < 30, "LTR left should be red, got ${ltrLeft.contentToString()}")

        val rtlRight = pixelAt(rtlImg, 350, 50)
        val rtlFarLeft = pixelAt(rtlImg, 50, 50)
        assertTrue(rtlRight[0] > 220 && rtlRight[2] < 30, "RTL right should be red, got ${rtlRight.contentToString()}")
        assertTrue(luma(rtlFarLeft) < 50.0, "RTL far left should be background, got ${rtlFarLeft.contentToString()}")
        assertEquals(LayoutDirection.Rtl.name, rtlOut.tree.layoutDirection)
    }

    @Test
    fun cropTreePasswordRedactionAndA11yAudit() {
        val dir = tempDir("snap-tree-a11y-")
        val cropOut = "$dir/badge.png"
        val treeOut = "$dir/tree.json"
        val auditOut = "$dir/audit.json"

        val catalog = snapshotCatalog("AuditApp") {
            screen("profile") {
                content {
                    Column(Modifier.fillMaxSize().background(Color(0xFF181818))) {
                        Box(
                            Modifier
                                .size(80.dp, 40.dp)
                                .background(Color(0xFF00C853))
                                .testTag("badge")
                                .semantics { text = AnnotatedString("PRO") }
                        )
                        BasicTextField(
                            value = "hunter2",
                            onValueChange = {},
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier
                                .size(200.dp, 48.dp)
                                .testTag("secret")
                                .semantics { password() },
                        )
                        // Deliberately unlabeled and small touch target to verify a11y audit.
                        Box(
                            Modifier
                                .size(20.dp, 20.dp)
                                .testTag("tiny_icon")
                                .clickable {}
                        )
                        Button(
                            onClick = {},
                            modifier = Modifier
                                .size(140.dp, 52.dp)
                                .testTag("save_btn")
                                .semantics { contentDescription = "Save profile" },
                        ) {
                            Text("Save")
                        }
                    }
                }
            }
        }

        val args = SnapshotArgs.parse(
            arrayOf(
                "--snap", cropOut,
                "--scene", "profile",
                "--device", "pixel-9",
                "--crop", "badge",
                "--tree", treeOut,
                "--a11y-audit", auditOut,
            )
        )
        val outcome = SnapshotCli.execute(args, catalog, engine)
        assertEquals(0, outcome.exitCode, outcome.stderr)

        val cropped = SnapshotIo.decodePng(SnapshotIo.readBytesFile(cropOut))
        assertTrue(cropped.width < DevicePresets.Pixel9.widthPx)
        assertTrue(cropped.height < DevicePresets.Pixel9.heightPx)
        val mid = pixelAt(cropped, cropped.width / 2, cropped.height / 2)
        assertTrue(mid[1] > 180 && mid[0] < 40, "Expected green cropped badge, got ${mid.contentToString()}")

        val treeJson = SnapshotIo.readTextFile(treeOut)
        assertTrue(treeJson.contains("\"testTag\": \"badge\""), "Tree missing badge tag")
        assertTrue(treeJson.contains("\"isPassword\": true"), "Tree missing isPassword flag")
        assertFalse(treeJson.contains("hunter2"), "Password value leaked into semantics tree JSON!")

        val auditJson = JsonParser.parse(SnapshotIo.readTextFile(auditOut)).asObjectOrNull()!!
        assertEquals(false, auditJson["passed"]?.asBoolOrNull())
        val rules = auditJson["issues"]!!.asArrayOrNull()!!.items.map {
            it.asObjectOrNull()!!["rule"]!!.asStringOrNull()
        }
        assertTrue("missing-label" in rules, "Expected missing-label issue in $rules")
        assertTrue("touch-target-size" in rules, "Expected touch-target-size issue in $rules")
    }

    @Test
    fun scriptReplayClicksTypesScrollsAndSwitchesTheme() {
        val dir = tempDir("snap-script-")
        val scriptPath = "$dir/script.json"
        val outPng = "$dir/after.png"
        val treeOut = "$dir/after_tree.json"

        var observedCount = 0
        var observedQuery = ""
        var observedDark = true
        var observedScrollPx = 0

        val catalog = snapshotCatalog("InteractiveApp") {
            screen("form") {
                content {
                    observedDark = isDark
                    var count by remember { mutableIntStateOf(0) }
                    var query by remember { mutableStateOf("") }
                    val scrollState = rememberScrollState()
                    observedCount = count
                    observedQuery = query
                    observedScrollPx = scrollState.value

                    Column(
                        Modifier
                            .fillMaxSize()
                            .background(if (isDark) Color(0xFF121212) else Color(0xFFF8F8FC))
                    ) {
                        Button(
                            onClick = { count++ },
                            modifier = Modifier.size(160.dp, 52.dp).testTag("inc_btn"),
                        ) {
                            Text("Count: $count")
                        }
                        BasicTextField(
                            value = query,
                            onValueChange = { query = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .background(Color.White)
                                .testTag("search_input"),
                        )
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .height(200.dp)
                                .verticalScroll(scrollState)
                                .testTag("scroller")
                        ) {
                            for (i in 0..30) {
                                BasicText("Row $i", Modifier.height(40.dp).fillMaxWidth())
                            }
                        }
                    }
                }
            }
        }

        SnapshotIo.writeTextFile(
            scriptPath,
            """
            [
              { "t": 0.05, "type": "tap", "key": "inc_btn" },
              { "t": 0.20, "type": "tap", "key": "inc_btn" },
              { "t": 0.35, "focus_key": "search_input" },
              { "t": 0.45, "type": "type", "text": "rune", "every": 0.02 },
              { "t": 0.70, "type": "scroll", "key": "scroller", "dy": 320, "dur": 0.1 },
              { "t": 0.90, "theme": "light" }
            ]
            """.trimIndent(),
        )

        val args = SnapshotArgs.parse(
            arrayOf(
                "--script", scriptPath,
                "--scene", "form",
                "--size", "480x400",
                "--snap", outPng,
                "--tree", treeOut,
                "--settle",
            )
        )
        val outcome = SnapshotCli.execute(args, catalog, engine)
        assertEquals(0, outcome.exitCode, outcome.stderr)
        assertEquals(2, observedCount, "Expected two taps to increment counter to 2")
        assertEquals("rune", observedQuery, "Expected typed text 'rune'")
        assertFalse(observedDark, "Expected mid-script theme switch to light")
        assertTrue(observedScrollPx > 0, "Expected scroll wheel replay to scroll container, got $observedScrollPx")

        val afterImg = SnapshotIo.decodePng(SnapshotIo.readBytesFile(outPng))
        assertTrue(luma(pixelAt(afterImg, 440, 360)) > 200.0, "Final frame background should be light")
    }

    @Test
    fun stripPlanBatchReuseAndChromeOverlay() {
        val dir = tempDir("snap-batch-")
        var setupCount = 0

        val catalog = snapshotCatalog("BatchApp") {
            screen("anim") {
                setup { setupCount++ }
                content {
                    var target by remember { mutableStateOf(0f) }
                    LaunchedEffect(Unit) { target = 200f }
                    val offsetX by animateFloatAsState(
                        targetValue = target,
                        animationSpec = tween(durationMillis = 500, easing = LinearEasing),
                    )
                    Box(Modifier.fillMaxSize().background(Color(0xFF202028))) {
                        Box(
                            Modifier
                                .offset { IntOffset(offsetX.roundToInt(), 40) }
                                .size(60.dp)
                                .background(Color(0xFFFF9800))
                        )
                    }
                }
            }
        }

        // 1. Filmstrip capture.
        val stripPath = "$dir/strip.png"
        val stripArgs = SnapshotArgs.parse(
            arrayOf(
                "--scene", "anim",
                "--size", "300x160",
                "--frames", "4",
                "--every", "10",
                "--cols", "2",
                "--strip", stripPath,
            )
        )
        val stripOutcome = SnapshotCli.execute(stripArgs, catalog, engine)
        assertEquals(0, stripOutcome.exitCode, stripOutcome.stderr)
        val stripImg = SnapshotIo.decodePng(SnapshotIo.readBytesFile(stripPath))
        assertEquals(300 * 2 + 4, stripImg.width)
        assertEquals(160 * 2 + 4, stripImg.height)

        // 2. Plan batch with paired at/out arrays must reuse one mounted host (setupCount increments by 1).
        setupCount = 0
        val p0 = "$dir/t0.png"
        val p1 = "$dir/t1.png"
        val p2 = "$dir/t2.png"
        val planPath = "$dir/plan.json"
        SnapshotIo.writeTextFile(
            planPath,
            """
            [
              {
                "scene": "anim",
                "size": "300x160",
                "at": [0.5, 0.0, 0.25],
                "out": ["${p2.replace("\\", "/")}", "${p0.replace("\\", "/")}", "${p1.replace("\\", "/")}"]
              }
            ]
            """.trimIndent(),
        )
        val planOutcome = SnapshotCli.execute(SnapshotArgs.parse(arrayOf("--plan", planPath)), catalog, engine)
        assertEquals(0, planOutcome.exitCode, planOutcome.stderr)
        assertEquals(1, setupCount, "Expected single-host reuse for monotone paired at/out shots")
        val img0 = SnapshotIo.decodePng(SnapshotIo.readBytesFile(p0))
        val img2 = SnapshotIo.decodePng(SnapshotIo.readBytesFile(p2))
        val diff = diffImages(img0, img2)
        assertTrue(diff.diffPixels > 0, "Expected animation frames at t=0.0 and t=0.5 to differ")

        // 3. System chrome overlay modifies status bar and gesture bar pixels.
        val plain = engine.renderShot(
            catalog,
            ResolvedShot.fromSingleArgs(
                SnapshotArgs.parse(arrayOf("--scene", "anim", "--device", "pixel-9")),
                catalog,
            ),
        ).image
        val withChrome = engine.renderShot(
            catalog,
            ResolvedShot.fromSingleArgs(
                SnapshotArgs.parse(arrayOf("--scene", "anim", "--device", "pixel-9", "--chrome")),
                catalog,
            ),
        ).image
        val chromeDiff = diffImages(plain, withChrome)
        assertNotNull(chromeDiff.diffImage)
        assertTrue(chromeDiff.diffPixels > 100, "Expected Android chrome overlay to paint visible pixels")
    }

    @Test
    fun headlessDispatcherIsThreadSafeAndEnforcesMaxTasksAndTimeoutDispose() {
        val dispatcher = HeadlessCoroutineDispatcher { 0L }
        val producers = 4
        val perProducer = 2_000
        val expected = producers * perProducer
        val counter = AtomicInteger(0)
        val done = AtomicBoolean(false)
        val startLatch = CountDownLatch(1)
        val finishLatch = CountDownLatch(producers)
        val executor = Executors.newFixedThreadPool(producers)

        try {
            repeat(producers) {
                executor.submit {
                    startLatch.await()
                    repeat(perProducer) {
                        dispatcher.dispatch(EmptyCoroutineContext, Runnable { counter.incrementAndGet() })
                    }
                    finishLatch.countDown()
                }
            }
            startLatch.countDown()
            while (!done.get()) {
                dispatcher.drain()
                if (finishLatch.await(1, TimeUnit.MILLISECONDS)) {
                    done.set(true)
                }
            }
            dispatcher.drain()
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
        assertEquals(expected, counter.get(), "Lost or corrupted dispatched tasks under concurrency")

        // Immediate timeout handle disposal must prevent execution on drain.
        var fired = false
        val handle = dispatcher.invokeOnTimeout(0L, Runnable { fired = true }, EmptyCoroutineContext)
        handle.dispose()
        dispatcher.drain()
        assertFalse(fired, "Disposed immediate timeout runnable must not run")

        // Exceeding maxTasks must throw instead of silently discarding tasks.
        repeat(10) {
            dispatcher.dispatch(EmptyCoroutineContext, Runnable {})
        }
        assertFailsWith<IllegalStateException> {
            dispatcher.drain(maxTasks = 5)
        }
        dispatcher.drain()
    }

    @Test
    fun setContentResetsRememberedStateViaMountRevision() {
        val env = SnapshotEnv(
            screenId = "reset-test",
            device = DevicePresets.Desktop.copy(widthDp = 200f, heightDp = 120f, scale = 1f),
        )
        var incrementFn: (() -> Unit)? = null
        var observedState = -1
        val screen: @androidx.compose.runtime.Composable SnapshotEnv.() -> Unit = {
            var count by remember { mutableIntStateOf(0) }
            incrementFn = { count++ }
            observedState = count
            BasicText("Count=$count")
        }

        HeadlessComposeHost(env, screen).use { host ->
            host.performSingleFrame()
            assertEquals(0, observedState)
            incrementFn!!.invoke()
            host.performSingleFrame()
            assertEquals(1, observedState)

            // Re-setting the exact same composable lambda must reset remembered state via key(mountRevision).
            host.setContent(screen)
            assertEquals(0, observedState, "Expected setContent to reset remembered state")
        }
    }

    @Test
    fun atZeroWithTreeAtSecondsKeepsExactZeroTimestamp() {
        val dir = tempDir("snap-t0-")
        val treeNoSettle = "$dir/tree_no_settle.json"
        val treeWithSettle = "$dir/tree_settle.json"

        val catalog = snapshotCatalog("ClockApp") {
            screen("static") {
                content {
                    Box(Modifier.fillMaxSize().background(Color(0xFF102030)).testTag("box"))
                }
            }
        }

        val noSettleOutcome = SnapshotCli.execute(
            SnapshotArgs.parse(
                arrayOf(
                    "--scene", "static",
                    "--size", "160x120",
                    "--at", "0.0",
                    "--tree-at", "0.0",
                    "--tree", treeNoSettle,
                )
            ),
            catalog,
            engine,
        )
        assertEquals(0, noSettleOutcome.exitCode, noSettleOutcome.stderr)
        val noSettleJson = JsonParser.parse(SnapshotIo.readTextFile(treeNoSettle)).asObjectOrNull()!!
        val primaryNoSettle = noSettleJson["primary"]!!.asObjectOrNull()!!
        val sampleNoSettle = noSettleJson["samples"]!!.asArrayOrNull()!!.items.first().asObjectOrNull()!!
        assertEquals(0.0, primaryNoSettle["virtualTimeSeconds"]?.asDoubleOrNull())
        assertEquals(0.0, sampleNoSettle["atSeconds"]?.asDoubleOrNull())

        val settleOutcome = SnapshotCli.execute(
            SnapshotArgs.parse(
                arrayOf(
                    "--scene", "static",
                    "--size", "160x120",
                    "--at", "0.0",
                    "--tree-at", "0.0",
                    "--settle",
                    "--tree", treeWithSettle,
                )
            ),
            catalog,
            engine,
        )
        assertEquals(0, settleOutcome.exitCode, settleOutcome.stderr)
        val settleJson = JsonParser.parse(SnapshotIo.readTextFile(treeWithSettle)).asObjectOrNull()!!
        val sampleSettle = settleJson["samples"]!!.asArrayOrNull()!!.items.first().asObjectOrNull()!!
        assertEquals(0.0, sampleSettle["atSeconds"]?.asDoubleOrNull(), "treeAt=0.0 must be sampled before settle advances time")
    }

    @Test
    fun hostInitExceptionCleansUpAndOutOfOrderUnbindPreservesActiveDelegate() {
        val outer = HeadlessCoroutineDispatcher { 0L }
        val inner = HeadlessCoroutineDispatcher { 0L }
        val outerToken = HeadlessMainDispatcher.bind(outer)
        try {
            val env = SnapshotEnv(
                screenId = "init-fail",
                device = DevicePresets.Desktop.copy(widthDp = 200f, heightDp = 120f, scale = 1f),
            )
            assertFailsWith<IllegalStateException> {
                HeadlessComposeHost(env) {
                    error("boom during init")
                }
            }
            assertSame(outer, HeadlessMainDispatcher.activeDelegate, "Init failure leaked main dispatcher binding")

            // Oversized surface must fail cleanly before modifying the active binding.
            val hugeEnv = SnapshotEnv(
                screenId = "huge-surface",
                device = DevicePresets.Desktop.copy(widthDp = 20_000f, heightDp = 20_000f, scale = 1f),
            )
            assertFailsWith<IllegalArgumentException> {
                HeadlessComposeHost(hugeEnv) {}
            }
            assertSame(outer, HeadlessMainDispatcher.activeDelegate)

            // Out-of-order unbind must remove only the matching token.
            val innerToken = HeadlessMainDispatcher.bind(inner)
            assertSame(inner, HeadlessMainDispatcher.activeDelegate)
            HeadlessMainDispatcher.unbind(outerToken)
            assertSame(inner, HeadlessMainDispatcher.activeDelegate, "Out-of-order unbind cleared active delegate")
            HeadlessMainDispatcher.unbind(innerToken)
        } finally {
            HeadlessMainDispatcher.unbind(outerToken)
        }
    }

    @Test
    fun unifiedTimelineFilmsMidTransitionAndResolvesSymbolicMarks() {
        val dir = tempDir("snap-mid-transition-")
        val scriptFile = "$dir/tap_transition.json"
        val stripFile = "$dir/strip.png"
        val midFile = "$dir/mid.png"
        val framesDir = "$dir/frames"
        val treeFile = "$dir/tree.json"

        val catalog = snapshotCatalog("TransitionApp") {
            screen("transition") {
                content {
                    var opened by remember { mutableStateOf(false) }
                    val progress by animateFloatAsState(
                        targetValue = if (opened) 1f else 0f,
                        animationSpec = tween(durationMillis = 200, easing = LinearEasing),
                        label = "open_progress",
                    )
                    val bg = Color(red = progress, green = 0.0f, blue = 1f - progress)
                    Column(Modifier.fillMaxSize().background(bg)) {
                        Box(
                            Modifier
                                .size(120.dp, 60.dp)
                                .clickable { opened = true }
                                .testTag("trigger_btn")
                        ) {
                            BasicText(if (opened) "OPENED" else "CLOSED")
                        }
                    }
                }
            }
        }

        SnapshotIo.writeTextFile(
            scriptFile,
            """
            [
              { "t": 0.05, "type": "tap", "key": "trigger_btn", "hold": 0.02 },
              { "t": 0.07, "mark": "tapped" }
            ]
            """.trimIndent(),
        )

        val outcome = SnapshotCli.execute(
            SnapshotArgs.parse(
                arrayOf(
                    "--scene", "transition",
                    "--size", "200x120",
                    "--scale", "1",
                    "--fps", "60",
                    "--script", scriptFile,
                    "--start", "tapped-0.07",
                    "--frames", "7",
                    "--every", "3",
                    "--cols", "7",
                    "--out", framesDir,
                    "--strip", stripFile,
                    "--at", "tapped+0.10",
                    "--snap", midFile,
                    "--tree", treeFile,
                    "--tree-at", "tapped-0.07,tapped+0.10",
                )
            ),
            catalog,
            engine,
        )
        assertEquals(0, outcome.exitCode, outcome.stderr)
        assertTrue(SnapshotIo.fileExists(stripFile), "strip PNG missing")
        assertTrue(SnapshotIo.fileExists(midFile), "mid-transition PNG missing")

        // Frame 0 (t=0.0, before tap at 0.05) must be pure blue.
        val f0 = SnapshotIo.decodePng(SnapshotIo.readBytesFile("$framesDir/frame_0000.png"))
        val p0 = pixelAt(f0, 150, 90)
        assertTrue(p0[0] < 10 && p0[2] > 240, "Frame 0 should be pre-tap blue, got ${p0.contentToString()}")

        // Mid-transition capture at tapped+0.10 (t=0.15, ~50% through 200ms linear tween) must be purple!
        val midImg = SnapshotIo.decodePng(SnapshotIo.readBytesFile(midFile))
        val pMid = pixelAt(midImg, 150, 90)
        assertTrue(
            pMid[0] in 70..190 && pMid[2] in 70..190,
            "Mid-transition frame at tapped+0.10 should be interpolated purple, got ${pMid.contentToString()}",
        )

        // Frame 6 (t=0.30, after 200ms tween completes at 0.25) must be pure red.
        val f6 = SnapshotIo.decodePng(SnapshotIo.readBytesFile("$framesDir/frame_0006.png"))
        val p6 = pixelAt(f6, 150, 90)
        assertTrue(p6[0] > 240 && p6[2] < 10, "Final strip frame should be post-transition red, got ${p6.contentToString()}")

        // Strip contact sheet must have 7 horizontal tiles separated by 4px default gutters.
        val stripImg = SnapshotIo.decodePng(SnapshotIo.readBytesFile(stripFile))
        assertEquals(200 * 7 + 4 * 6, stripImg.width)
        assertEquals(120, stripImg.height)

        // Semantics tree samples before and after tap must show CLOSED -> OPENED.
        val treeJson = JsonParser.parse(SnapshotIo.readTextFile(treeFile)).asObjectOrNull()!!
        val samples = treeJson["samples"]!!.asArrayOrNull()!!.items
        assertEquals(2, samples.size)
        assertTrue(samples[0].toJsonString().contains("CLOSED"))
        assertTrue(samples[1].toJsonString().contains("OPENED"))
    }

    @Test
    fun midGestureAtCapturesHalfwayThroughDragAndDynamicAwaitKeyMarkShifts() {
        val dir = tempDir("snap-mid-drag-await-")
        val dragScript = "$dir/drag.json"
        val midDragPng = "$dir/mid_drag.png"

        var lastDragX = 0f
        val dragCatalog = snapshotCatalog("DragApp") {
            screen("drag") {
                content {
                    var dx by remember { mutableStateOf(0f) }
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(Color.Black)
                            .pointerInput(Unit) {
                                detectDragGestures { change, dragAmount ->
                                    change.consume()
                                    dx += dragAmount.x
                                    lastDragX = dx
                                }
                            }
                            .testTag("drag_pad"),
                    ) {
                        BasicText("dx=${dx.roundToInt()}", modifier = Modifier.testTag("dx_label"))
                    }
                }
            }
        }

        SnapshotIo.writeTextFile(
            dragScript,
            """
            [
              { "t": 0.0, "mark": "drag_start" },
              { "t": 0.0, "type": "drag", "x": 20, "y": 50, "dx": 160, "dy": 0, "dur": 0.4, "steps": 8 }
            ]
            """.trimIndent(),
        )

        val dragOutcome = SnapshotCli.execute(
            SnapshotArgs.parse(
                arrayOf(
                    "--scene", "drag",
                    "--size", "240x120",
                    "--scale", "1",
                    "--fps", "60",
                    "--script", dragScript,
                    "--at", "drag_start+0.20",
                    "--snap", midDragPng,
                )
            ),
            dragCatalog,
            engine,
        )
        assertEquals(0, dragOutcome.exitCode, dragOutcome.stderr)
        assertTrue(
            lastDragX in 40f..120f,
            "Expected --at drag_start+0.20 to stop mid-drag (around 80px of 160px), got $lastDragX",
        )

        // Dynamic mark placed after await_key must shift with the actual virtual clock!
        val awaitScript = "$dir/await_mark.json"
        val awaitPng = "$dir/await_ready.png"
        val awaitCatalog = snapshotCatalog("AwaitApp") {
            screen("async_card") {
                content {
                    var ready by remember { mutableStateOf(false) }
                    LaunchedEffect(Unit) {
                        delay(200)
                        ready = true
                    }
                    val fade by animateFloatAsState(
                        targetValue = if (ready) 1f else 0f,
                        animationSpec = tween(durationMillis = 200, easing = LinearEasing),
                        label = "ready_fade",
                    )
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(Color(red = 0f, green = fade, blue = 1f - fade)),
                    ) {
                        if (ready) {
                            BasicText("READY", modifier = Modifier.testTag("ready_badge"))
                        }
                    }
                }
            }
        }
        SnapshotIo.writeTextFile(
            awaitScript,
            """
            [
              { "t": 0.02, "type": "await_key", "key": "ready_badge", "wait": 1.0 },
              { "t": 0.02, "mark": "ready" }
            ]
            """.trimIndent(),
        )
        val awaitOutcome = SnapshotCli.execute(
            SnapshotArgs.parse(
                arrayOf(
                    "--scene", "async_card",
                    "--size", "160x100",
                    "--scale", "1",
                    "--fps", "60",
                    "--script", awaitScript,
                    "--at", "ready+0.10",
                    "--snap", awaitPng,
                )
            ),
            awaitCatalog,
            engine,
        )
        assertEquals(0, awaitOutcome.exitCode, awaitOutcome.stderr)
        val awaitImg = SnapshotIo.decodePng(SnapshotIo.readBytesFile(awaitPng))
        val pAwait = pixelAt(awaitImg, 80, 50)
        // Ready appeared at ~0.20s, so ready+0.10s is ~50% through the 200ms blue->green fade.
        assertTrue(
            pAwait[1] in 65..195 && pAwait[2] in 65..195,
            "Expected ready+0.10 after await_key to land mid-fade, got ${pAwait.contentToString()}",
        )

        // Unknown mark must fail fast with a descriptive message.
        val badOutcome = SnapshotCli.execute(
            SnapshotArgs.parse(
                arrayOf(
                    "--scene", "async_card",
                    "--size", "160x100",
                    "--script", awaitScript,
                    "--at", "missing_mark+0.1",
                    "--snap", "$dir/never.png",
                )
            ),
            awaitCatalog,
            engine,
        )
        assertTrue(badOutcome.exitCode != 0, "Expected non-zero exit code for unknown mark")
        assertTrue(
            badOutcome.stderr.contains("missing_mark") && badOutcome.stderr.contains("ready"),
            "Expected error listing unknown and available marks, got: ${badOutcome.stderr}",
        )
    }
}
