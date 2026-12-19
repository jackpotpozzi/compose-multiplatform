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

import android.content.res.Configuration
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlinx.coroutines.delay
import org.jetbrains.compose.snapshot.inspect.ERR_INVALID_REQUEST
import org.jetbrains.compose.snapshot.inspect.MAX_REQUEST_BYTES
import org.jetbrains.compose.snapshot.inspect.PlatformInspectTransport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidSnapshotHostTest {
    private lateinit var tempDir: File
    private var controller: ActivityController<ComponentActivity>? = null

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("android-snapshot-test").toFile()
    }

    @After
    fun tearDown() {
        controller?.let {
            ignoreErrors { it.pause().stop().destroy() }
        }
        controller = null
        AndroidSnapshotActivityProvider.setActivityFactory(null)
        tempDir.deleteRecursively()
    }

    private fun testCatalog(): SnapshotCatalog = snapshotCatalog("AndroidTestApp") {
        defaultDevice = DevicePresets.Pixel9
        defaultTheme = SnapshotTheme.Dark

        screen("home", group = "main", title = "Home") {
            variant("light", theme = SnapshotTheme.Light)
            variant("tablet", device = DevicePresets.AndroidTablet, theme = SnapshotTheme.Light)
            content {
                val bg = if (isDark) Color(0xFF101828) else Color(0xFFF5F7FA)
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(bg)
                        .testTag("root_home"),
                ) {
                    Box(
                        Modifier
                            .size(width = 120.dp, height = 60.dp)
                            .background(Color(0xFFFF3344))
                            .testTag("accent_box"),
                    )
                    BasicText(
                        text = if (isDark) "Dark Mode" else "Light Mode",
                        modifier = Modifier.testTag("mode_label"),
                    )
                    TextField(
                        value = "SuperSecret123!",
                        onValueChange = {},
                        modifier = Modifier
                            .testTag("password_field")
                            .semantics { password() },
                    )
                }
            }
        }

        screen("rtl_env", group = "main", title = "RTL & Insets") {
            content {
                val cfg = LocalConfiguration.current
                val density = LocalDensity.current
                val dir = LocalLayoutDirection.current
                val statusTopPx = WindowInsets.statusBars.getTop(density)
                val imeBottomPx = WindowInsets.ime.getBottom(density)
                val isRtlConfig = cfg.layoutDirection == View.LAYOUT_DIRECTION_RTL
                val isNightConfig =
                    (cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(if (isNightConfig) Color(0xFF001122) else Color(0xFFEEFFDD)),
                ) {
                    BasicText(
                        text = "dir=${dir.name} cfgRtl=$isRtlConfig font=${density.fontScale} " +
                            "statusTop=$statusTopPx imeBottom=$imeBottomPx locale=${locale ?: "none"} " +
                            "safeTop=${safeArea.top} kb=${keyboardInsetDp}",
                        modifier = Modifier.testTag("env_probe"),
                    )
                    Row(Modifier.fillMaxWidth().height(40.dp)) {
                        Box(
                            Modifier
                                .width(60.dp)
                                .height(40.dp)
                                .background(Color.Cyan)
                                .testTag("leading_box"),
                        )
                    }
                }
            }
        }

        screen("a11y_bad", group = "audit") {
            content {
                Column(Modifier.fillMaxSize().background(Color.White)) {
                    // Intentionally unlabeled AND smaller than 48dp touch target on mobile.
                    Box(
                        Modifier
                            .size(20.dp)
                            .background(Color.Magenta)
                            .clickable {}
                            .testTag("tiny_unlabeled"),
                    )
                    Box(
                        Modifier
                            .size(56.dp)
                            .background(Color.Blue)
                            .semantics { contentDescription = "Valid Button" }
                            .clickable {}
                            .testTag("valid_btn"),
                    )
                }
            }
        }

        screen("counter", group = "script") {
            content {
                var count by remember { mutableIntStateOf(0) }
                val indicatorColor = if (count == 0) Color(0xFFFF0000) else Color(0xFF00CC44)
                Column(Modifier.fillMaxSize().background(Color.Black)) {
                    Box(
                        Modifier
                            .size(width = 160.dp, height = 80.dp)
                            .background(indicatorColor)
                            .semantics { contentDescription = "Increment" }
                            .clickable { count++ }
                            .testTag("inc_btn"),
                    )
                    BasicText(
                        text = "Count: $count",
                        modifier = Modifier.testTag("count_label"),
                    )
                }
            }
        }

        screen("anim", group = "script") {
            content {
                val frac by animateFloatAsState(
                    targetValue = if (virtualTimeSeconds >= 0.1) 1f else 0f,
                    animationSpec = tween(durationMillis = 120),
                    label = "anim_frac",
                )
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color(red = frac, green = 0.2f, blue = 1f - frac))
                        .testTag("anim_box"),
                )
            }
        }
    }

    @Test
    fun pngEncodeDecodeRoundTripPreservesExactRgbaChannels() {
        val width = 4
        val height = 2
        val expected = byteArrayOf(
            // Row 0: pure R, G, B, White (opaque)
            255.toByte(), 0, 0, 255.toByte(),
            0, 255.toByte(), 0, 255.toByte(),
            0, 0, 255.toByte(), 255.toByte(),
            255.toByte(), 255.toByte(), 255.toByte(), 255.toByte(),
            // Row 1: Black opaque, translucent coral, translucent cyan, fully transparent
            0, 0, 0, 255.toByte(),
            255.toByte(), 100.toByte(), 50.toByte(), 128.toByte(),
            10.toByte(), 200.toByte(), 240.toByte(), 64.toByte(),
            0, 0, 0, 0,
        )
        val image = RgbaImage(width, height, expected)
        val pngBytes = SnapshotIo.encodePng(image)
        assertTrue("Encoded PNG must be non-empty", pngBytes.size > 16)
        assertEquals(0x89.toByte(), pngBytes[0])
        assertEquals('P'.code.toByte(), pngBytes[1])
        assertEquals('N'.code.toByte(), pngBytes[2])
        assertEquals('G'.code.toByte(), pngBytes[3])

        val decoded = SnapshotIo.decodePng(pngBytes)
        assertEquals(width, decoded.width)
        assertEquals(height, decoded.height)
        for (i in expected.indices) {
            val exp = expected[i].toInt() and 0xFF
            val act = decoded.pixels[i].toInt() and 0xFF
            assertEquals("Channel byte mismatch at index $i (pixel ${i / 4}, ch ${i % 4})", exp, act)
        }

        // Cross-check encoded PNG bytes with independent JDK ImageIO decoder.
        val imageIo = ImageIO.read(ByteArrayInputStream(pngBytes))
        assertEquals(width, imageIo.width)
        assertEquals(height, imageIo.height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val off = (y * width + x) * 4
                val argb = imageIo.getRGB(x, y)
                val actR = (argb ushr 16) and 0xFF
                val actG = (argb ushr 8) and 0xFF
                val actB = argb and 0xFF
                val actA = (argb ushr 24) and 0xFF
                assertEquals("ImageIO R mismatch at ($x, $y)", expected[off].toInt() and 0xFF, actR)
                assertEquals("ImageIO G mismatch at ($x, $y)", expected[off + 1].toInt() and 0xFF, actG)
                assertEquals("ImageIO B mismatch at ($x, $y)", expected[off + 2].toInt() and 0xFF, actB)
                assertEquals("ImageIO A mismatch at ($x, $y)", expected[off + 3].toInt() and 0xFF, actA)
            }
        }
    }

    @Test
    fun imageIoVerifiesExactRenderedChannelsForAccentAndBackgrounds() {
        val catalog = testCatalog()
        val engine = AndroidSnapshotEngine()
        val darkPath = File(tempDir, "channel_check_dark.png").path
        val lightPath = File(tempDir, "channel_check_light.png").path

        assertEquals(
            0,
            SnapshotCli.execute(
                SnapshotArgs(scene = "main/home", device = "android-compact", theme = "dark", snap = darkPath),
                catalog,
                engine,
            ).exitCode,
        )
        assertEquals(
            0,
            SnapshotCli.execute(
                SnapshotArgs(scene = "main/home", device = "android-compact", theme = "light", snap = lightPath),
                catalog,
                engine,
            ).exitCode,
        )

        val darkBuf = ImageIO.read(File(darkPath))
        val accentPx = darkBuf.getRGB(40, 40)
        assertEquals("accent #FF3344 R", 0xFF, (accentPx ushr 16) and 0xFF)
        assertEquals("accent #FF3344 G", 0x33, (accentPx ushr 8) and 0xFF)
        assertEquals("accent #FF3344 B", 0x44, accentPx and 0xFF)
        assertEquals("accent #FF3344 A", 0xFF, (accentPx ushr 24) and 0xFF)

        val darkBgPx = darkBuf.getRGB(darkBuf.width - 20, darkBuf.height - 20)
        assertEquals("darkBg #101828 R", 0x10, (darkBgPx ushr 16) and 0xFF)
        assertEquals("darkBg #101828 G", 0x18, (darkBgPx ushr 8) and 0xFF)
        assertEquals("darkBg #101828 B", 0x28, darkBgPx and 0xFF)
        assertEquals("darkBg #101828 A", 0xFF, (darkBgPx ushr 24) and 0xFF)

        val lightBuf = ImageIO.read(File(lightPath))
        val lightBgPx = lightBuf.getRGB(lightBuf.width - 20, lightBuf.height - 20)
        assertEquals("lightBg #F5F7FA R", 0xF5, (lightBgPx ushr 16) and 0xFF)
        assertEquals("lightBg #F5F7FA G", 0xF7, (lightBgPx ushr 8) and 0xFF)
        assertEquals("lightBg #F5F7FA B", 0xFA, lightBgPx and 0xFF)
        assertEquals("lightBg #F5F7FA A", 0xFF, (lightBgPx ushr 24) and 0xFF)
    }

    @Test
    fun capturesPixel9AndTabletInLightAndDarkThemesWithChrome() {
        val catalog = testCatalog()
        val engine = AndroidSnapshotEngine()

        val darkPhonePath = File(tempDir, "home_pixel9_dark.png").path
        val lightPhonePath = File(tempDir, "home_pixel9_light.png").path
        val chromePhonePath = File(tempDir, "home_pixel9_chrome.png").path
        val tabletPath = File(tempDir, "home_tablet_light.png").path

        val darkOutcome = SnapshotCli.execute(
            SnapshotArgs(scene = "main/home", device = "pixel-9", theme = "dark", snap = darkPhonePath),
            catalog,
            engine,
        )
        assertEquals(darkOutcome.stderr, 0, darkOutcome.exitCode)
        val darkImg = SnapshotIo.decodePng(SnapshotIo.readBytesFile(darkPhonePath))
        assertEquals(DevicePresets.Pixel9.widthPx, darkImg.width)
        assertEquals(DevicePresets.Pixel9.heightPx, darkImg.height)

        val lightOutcome = SnapshotCli.execute(
            SnapshotArgs(scene = "main/home", device = "pixel-9", theme = "light", snap = lightPhonePath),
            catalog,
            engine,
        )
        assertEquals(lightOutcome.stderr, 0, lightOutcome.exitCode)
        val lightImg = SnapshotIo.decodePng(SnapshotIo.readBytesFile(lightPhonePath))
        assertEquals(DevicePresets.Pixel9.widthPx, lightImg.width)
        assertEquals(DevicePresets.Pixel9.heightPx, lightImg.height)

        // Bottom-right background pixel must clearly differ between Dark and Light themes.
        val darkBg = sampleRgba(darkImg, darkImg.width - 20, darkImg.height - 20)
        val lightBg = sampleRgba(lightImg, lightImg.width - 20, lightImg.height - 20)
        assertTrue("Dark background should be dark: $darkBg", darkBg[0] < 40 && darkBg[1] < 40)
        assertTrue("Light background should be bright: $lightBg", lightBg[0] > 220 && lightBg[1] > 220)

        // Verify simulated Android chrome modifies pixels in the status bar area.
        val chromeOutcome = SnapshotCli.execute(
            SnapshotArgs(scene = "main/home", device = "pixel-9", theme = "dark", chrome = true, snap = chromePhonePath),
            catalog,
            engine,
        )
        assertEquals(chromeOutcome.stderr, 0, chromeOutcome.exitCode)
        val chromeImg = SnapshotIo.decodePng(SnapshotIo.readBytesFile(chromePhonePath))
        val chromeDiff = diffImages(darkImg, chromeImg, thresholdPercent = 0.0, generateDiffImage = false)
        assertTrue("Chrome overlay must alter status/gesture pixels", chromeDiff.diffPixels > 100)

        // Android Tablet 1280x800 @ 2x -> 2560x1600 px
        val tabletOutcome = SnapshotCli.execute(
            SnapshotArgs(scene = "main/home", device = "android-tablet", theme = "light", snap = tabletPath),
            catalog,
            engine,
        )
        assertEquals(tabletOutcome.stderr, 0, tabletOutcome.exitCode)
        val tabletImg = SnapshotIo.decodePng(SnapshotIo.readBytesFile(tabletPath))
        assertEquals(2560, tabletImg.width)
        assertEquals(1600, tabletImg.height)
    }

    @Test
    fun appliesRtlLayoutDirectionFontScaleLocaleAndWindowInsets() {
        val catalog = testCatalog()
        val treePath = File(tempDir, "rtl_tree.json").path
        val outcome = SnapshotCli.execute(
            SnapshotArgs(
                scene = "main/rtl_env",
                device = "android-compact",
                theme = "dark",
                layoutDirection = LayoutDirection.Rtl,
                locale = "ar",
                textScale = 1.75f,
                safeArea = SnapshotInsetsDp(top = 40f, right = 0f, bottom = 24f, left = 0f),
                keyboardInsetDp = 280f,
                treePath = treePath,
            ),
            catalog,
            AndroidSnapshotEngine(),
        )
        assertEquals(outcome.stderr, 0, outcome.exitCode)
        val treeText = SnapshotIo.readTextFile(treePath)
        assertTrue("Expected RTL direction in semantics tree: $treeText", treeText.contains("dir=Rtl"))
        assertTrue("Expected Configuration RTL in semantics tree: $treeText", treeText.contains("cfgRtl=true"))
        assertTrue("Expected fontScale 1.75 in semantics tree: $treeText", treeText.contains("font=1.75"))
        assertTrue("Expected statusBars inset 80px (40dp*2): $treeText", treeText.contains("statusTop=80"))
        assertTrue("Expected IME inset 560px (280dp*2): $treeText", treeText.contains("imeBottom=560"))
        assertTrue("Expected locale ar: $treeText", treeText.contains("locale=ar"))

        // In RTL, leading_box (width 60dp = 120px) must be anchored on the right edge (x = 720 - 120 = 600).
        val treeJson = JsonParser.parse(treeText)
        val nodes = treeJson["nodes"]!!.asArrayOrNull()!!.items
        val leading = nodes.first { it["testTag"]?.asStringOrNull() == "leading_box" }
        val xPx = leading["boundsPx"]!!.asArrayOrNull()!!.items[0].asIntOrNull()!!
        assertEquals("RTL leading_box should sit on the right edge", 600, xPx)
    }

    @Test
    fun cropsByTestTagRedactsPasswordsAndAuditsAccessibility() {
        val catalog = testCatalog()
        val cropPath = File(tempDir, "cropped_accent.png").path
        val treePath = File(tempDir, "home_tree.json").path
        val auditPath = File(tempDir, "bad_audit.json").path

        val homeOutcome = SnapshotCli.execute(
            SnapshotArgs(
                scene = "main/home",
                device = "android-compact",
                theme = "dark",
                crops = listOf(CropSpec.ByKey("accent_box")),
                snap = cropPath,
                treePath = treePath,
            ),
            catalog,
            AndroidSnapshotEngine(),
        )
        assertEquals(homeOutcome.stderr, 0, homeOutcome.exitCode)
        val cropped = SnapshotIo.decodePng(SnapshotIo.readBytesFile(cropPath))
        // android-compact scale is 2.0: 120x60dp -> 240x120px
        assertEquals(240, cropped.width)
        assertEquals(120, cropped.height)
        val center = sampleRgba(cropped, 120, 60)
        assertTrue("Cropped pixel should be accent red (#FF3344), got $center", center[0] > 240 && center[1] in 40..65 && center[2] in 55..80)

        val treeRaw = SnapshotIo.readTextFile(treePath)
        assertFalse("Password text must be redacted from semantics tree dump", treeRaw.contains("SuperSecret123!"))
        assertTrue("Password node must carry isPassword=true", treeRaw.contains("\"isPassword\": true"))

        val auditOutcome = SnapshotCli.execute(
            SnapshotArgs(
                scene = "audit/a11y_bad",
                device = "android-compact",
                a11yAuditPath = auditPath,
            ),
            catalog,
            AndroidSnapshotEngine(),
        )
        assertEquals(auditOutcome.stderr, 0, auditOutcome.exitCode)
        val auditJson = JsonParser.parse(SnapshotIo.readTextFile(auditPath))
        assertEquals(false, auditJson["passed"]?.asBoolOrNull())
        assertTrue((auditJson["errorCount"]?.asIntOrNull() ?: 0) >= 1)
        assertTrue((auditJson["warningCount"]?.asIntOrNull() ?: 0) >= 1)
        val issueRules = auditJson["issues"]!!.asArrayOrNull()!!.items.mapNotNull { it["rule"]?.asStringOrNull() }
        assertTrue("Expected missing-label rule, got $issueRules", "missing-label" in issueRules)
        assertTrue("Expected touch-target-size rule, got $issueRules", "touch-target-size" in issueRules)
    }

    @Test
    fun rendersFilmstripAndBatchPlanReusingSingleActivity() {
        val catalog = testCatalog()
        var createdActivities = 0
        AndroidSnapshotActivityProvider.setActivityFactory {
            createdActivities++
            controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            controller!!.get()
        }

        val stripPath = File(tempDir, "anim_strip.png").path
        val stripOutcome = SnapshotCli.execute(
            SnapshotArgs(
                scene = "script/anim",
                sizeDp = 100f to 60f,
                scale = 1f,
                frames = 4,
                every = 4,
                cols = 2,
                stripPath = stripPath,
            ),
            catalog,
            AndroidSnapshotEngine(),
        )
        assertEquals(stripOutcome.stderr, 0, stripOutcome.exitCode)
        val stripImg = SnapshotIo.decodePng(SnapshotIo.readBytesFile(stripPath))
        // 2x2 grid of 100x60 tiles with 4px gutter -> 204x124 px
        assertEquals(204, stripImg.width)
        assertEquals(124, stripImg.height)
        val tile0 = sampleRgba(stripImg, 50, 30)
        val tile3 = sampleRgba(stripImg, 154, 94)
        assertTrue(
            "Expected filmstrip animation frames to differ (tile0=$tile0, tile3=$tile3)",
            tile3[0] > tile0[0] + 50 && tile0[2] > tile3[2] + 50,
        )

        createdActivities = 0
        val planOut1 = File(tempDir, "plan_home_dark.png").path
        val planOut2 = File(tempDir, "plan_home_light.png").path
        val planOut3 = File(tempDir, "plan_counter.png").path
        val planFile = File(tempDir, "plan.json")
        planFile.writeText(
            """
            {
              "defaults": { "device": "android-compact", "fps": 60 },
              "shots": [
                { "screen": "main/home", "theme": "dark", "out": "${planOut1.replace("\\", "\\\\")}" },
                { "screen": "main/home", "variant": "light", "out": "${planOut2.replace("\\", "\\\\")}" },
                { "screen": "script/counter", "out": "${planOut3.replace("\\", "\\\\")}" }
              ]
            }
            """.trimIndent()
        )
        val planOutcome = SnapshotCli.execute(
            SnapshotArgs(plan = planFile.path, manifestPath = File(tempDir, "manifest.json").path),
            catalog,
            AndroidSnapshotEngine(),
        )
        assertEquals(planOutcome.stderr, 0, planOutcome.exitCode)
        assertEquals("Plan must reuse a single Activity across all shots", 1, createdActivities)
        assertEquals(3, planOutcome.results.size)
        assertTrue(File(planOut1).exists() && File(planOut2).exists() && File(planOut3).exists())
        assertTrue(File(tempDir, "manifest.json").exists())
    }

    @Test
    fun replaysScriptTapUpdatingPixelsAndSemantics() {
        val catalog = testCatalog()
        val scriptFile = File(tempDir, "tap.json")
        val snapPath = File(tempDir, "after_tap.png").path
        val treePath = File(tempDir, "after_tap.json").path
        scriptFile.writeText(
            """
            {
              "events": [
                { "t": 0.05, "type": "tap", "key": "inc_btn" }
              ]
            }
            """.trimIndent()
        )
        val outcome = SnapshotCli.execute(
            SnapshotArgs(
                scene = "script/counter",
                device = "android-compact",
                scriptPath = scriptFile.path,
                snap = snapPath,
                treePath = treePath,
            ),
            catalog,
            AndroidSnapshotEngine(),
        )
        assertEquals(outcome.stderr, 0, outcome.exitCode)
        val treeRaw = SnapshotIo.readTextFile(treePath)
        assertTrue("Expected counter semantics text to update after scripted tap: $treeRaw", treeRaw.contains("Count: 1"))

        val img = SnapshotIo.decodePng(SnapshotIo.readBytesFile(snapPath))
        // inc_btn is at top-left (160x80dp @ 2x = 320x160px) -> turned green (#00CC44) after tap.
        val px = sampleRgba(img, 80, 40)
        assertTrue("Expected green button pixel after tap, got $px", px[1] > 180 && px[0] < 30)
    }

    @Test
    fun diffBaselinePassesMatchAndFailsMismatch() {
        val catalog = testCatalog()
        val baselinePath = File(tempDir, "baseline.png").path
        val actualPath = File(tempDir, "actual.png").path
        val diffOutPath = File(tempDir, "diff.png").path
        val engine = AndroidSnapshotEngine()

        assertEquals(
            0,
            SnapshotCli.execute(
                SnapshotArgs(scene = "main/home", device = "android-compact", theme = "dark", snap = baselinePath),
                catalog,
                engine,
            ).exitCode,
        )

        val matchOutcome = SnapshotCli.execute(
            SnapshotArgs(
                scene = "main/home",
                device = "android-compact",
                theme = "dark",
                snap = actualPath,
                diffBaselineDir = baselinePath,
                diffThresholdPercent = 0.0,
            ),
            catalog,
            engine,
        )
        assertEquals(0, matchOutcome.exitCode)
        assertEquals(true, matchOutcome.results.single().diffResult?.passed)

        val mismatchOutcome = SnapshotCli.execute(
            SnapshotArgs(
                scene = "main/home",
                device = "android-compact",
                theme = "light",
                snap = actualPath,
                diffBaselineDir = baselinePath,
                diffOutDir = diffOutPath,
                diffThresholdPercent = 0.5,
            ),
            catalog,
            engine,
        )
        assertEquals(1, mismatchOutcome.exitCode)
        assertEquals(false, mismatchOutcome.results.single().diffResult?.passed)
        assertTrue("Expected diff highlight PNG to be written", File(diffOutPath).exists())
    }

    @Test
    fun inspectTransportLoopbackTcpRoundTripAndSecurityValidation() {
        val server = PlatformInspectTransport.createServer("tcp://127.0.0.1:0") { line ->
            """{"echo":$line}"""
        }
        try {
            assertTrue(server.isRunning)
            assertEquals("tcp-loopback", server.transportName)
            assertTrue(server.endpoint.startsWith("tcp://127.0.0.1:"))
            val port = server.endpoint.substringAfterLast(':').toInt()
            assertTrue(port in 1..65535)

            Socket("127.0.0.1", port).use { socket ->
                val writer = OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8)
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))

                writer.write("""{"jsonrpc":"2.0","id":1,"method":"hello"}""" + "\n")
                writer.flush()
                val reply = reader.readLine()
                assertEquals("""{"echo":{"jsonrpc":"2.0","id":1,"method":"hello"}}""", reply)

                // Oversized line (> 1 MiB) must be rejected with JSON-RPC -32600.
                writer.write("a".repeat(MAX_REQUEST_BYTES + 32) + "\n")
                writer.flush()
                val errorReply = reader.readLine()
                assertNotNull("Expected -32600 error reply for oversized line", errorReply)
                assertTrue(
                    "Expected error code $ERR_INVALID_REQUEST in '$errorReply'",
                    errorReply!!.contains(ERR_INVALID_REQUEST.toString()),
                )
            }
        } finally {
            server.close()
        }
        assertFalse(server.isRunning)

        // Verify strict loopback & abstract socket name validation rejects unsafe endpoints.
        val badEndpoints = listOf(
            "",
            "0.0.0.0:9000",
            "tcp://0.0.0.0:9000",
            "localhost:9000",
            "192.168.1.10:9000",
            "tcp://example.com:9000",
            "localabstract:",
            "localabstract:bad/slash",
            "localabstract:${"a".repeat(107)}",
            "tcp://127.0.0.1:99999",
        )
        for (bad in badEndpoints) {
            try {
                val unexpected = PlatformInspectTransport.createServer(bad) { null }
                unexpected.close()
                fail("Expected IllegalArgumentException for unsafe endpoint '$bad'")
            } catch (_: IllegalArgumentException) {
                // Expected.
            }
        }
    }

    @Test
    fun remountWithSameLambdaResetsRememberState() {
        val actCtrl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller = actCtrl
        val env = SnapshotEnv(
            screenId = "test/remount",
            device = DevicePresets.AndroidCompact,
            theme = SnapshotTheme.Dark,
        )
        val screenLambda: @Composable SnapshotEnv.() -> Unit = {
            var count by remember { mutableIntStateOf(0) }
            Column(Modifier.fillMaxSize()) {
                Box(
                    Modifier
                        .size(100.dp)
                        .semantics { contentDescription = "Bump" }
                        .clickable { count++ }
                        .testTag("bump_btn"),
                )
                BasicText("Counter=$count", modifier = Modifier.testTag("counter_val"))
            }
        }
        val host = AndroidSnapshotHost(
            activity = actCtrl.get(),
            initialEnv = env,
            initialContent = screenLambda,
        )
        try {
            assertTrue(host.captureSemantics().nodes.any { it.text == "Counter=0" })
            assertTrue(performSemanticActionOnOwners(host.semanticsOwners(), null, "bump_btn", "click", null))
            host.drainAndLayout()
            assertTrue(host.captureSemantics().nodes.any { it.text == "Counter=1" })

            // Remount exact same lambda instance: key(contentRevision) must reset remember state.
            host.mount(env, resetClock = true, content = screenLambda)
            assertTrue(
                "Expected remember state to reset to Counter=0 on remount",
                host.captureSemantics().nodes.any { it.text == "Counter=0" },
            )
        } finally {
            host.close()
        }
    }

    @Test
    fun renderShotRunsSetupBeforeCompositionAndTeardownAfter() {
        val lifecycle = ArrayList<String>()
        val catalog = snapshotCatalog("LifecycleTest") {
            defaultDevice = DevicePresets.AndroidCompact
            globalSetup { lifecycle.add("globalSetup") }
            globalTeardown { lifecycle.add("globalTeardown") }
            screen("one") {
                variant("v1", setup = { lifecycle.add("variantSetup") })
                setup { lifecycle.add("screenSetup") }
                teardown { lifecycle.add("screenTeardown") }
                content {
                    remember {
                        lifecycle.add("compose")
                        true
                    }
                    BasicText("ok")
                }
            }
        }
        val shot = ResolvedShot.fromSingleArgs(
            SnapshotArgs(scene = "one", variant = "v1"),
            catalog,
        )
        AndroidSnapshotEngine().renderShot(catalog, shot)
        assertEquals(
            listOf("globalSetup", "screenSetup", "variantSetup", "compose", "screenTeardown", "globalTeardown"),
            lifecycle,
        )
    }

    @Test
    fun runPlanKeepsSetupAliveAcrossReusedMonotonicShots() {
        val lifecycle = ArrayList<String>()
        val catalog = snapshotCatalog("ReuseLifecycleTest") {
            defaultDevice = DevicePresets.AndroidCompact
            globalSetup { lifecycle.add("globalSetup") }
            globalTeardown { lifecycle.add("globalTeardown") }
            screen("alpha") {
                setup { lifecycle.add("alphaSetup") }
                teardown { lifecycle.add("alphaTeardown") }
                content { BasicText("alpha t=$virtualTimeSeconds") }
            }
            screen("beta") {
                setup { lifecycle.add("betaSetup") }
                teardown { lifecycle.add("betaTeardown") }
                content { BasicText("beta") }
            }
        }
        val out1 = File(tempDir, "reuse_a1.png").path
        val out2 = File(tempDir, "reuse_a2.png").path
        val out3 = File(tempDir, "reuse_b1.png").path
        val baseArgs = SnapshotArgs()
        val shots = SnapshotPlanParser.parse(
            """
            [
              { "screen": "alpha", "at": 0.0, "out": "${out1.replace("\\", "\\\\")}" },
              { "screen": "alpha", "at": 0.1, "out": "${out2.replace("\\", "\\\\")}" },
              { "screen": "beta", "at": 0.0, "out": "${out3.replace("\\", "\\\\")}" }
            ]
            """.trimIndent(),
            baseArgs,
            catalog,
        )
        val results = AndroidSnapshotEngine().runPlan(catalog, shots)
        assertEquals(3, results.size)
        assertEquals(
            listOf(
                "globalSetup",
                "alphaSetup",
                "alphaTeardown",
                "globalTeardown",
                "globalSetup",
                "betaSetup",
                "betaTeardown",
                "globalTeardown",
            ),
            lifecycle,
        )
    }

    @Test
    fun recomposerPropagatesUncaughtCoroutineException() {
        val actCtrl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller = actCtrl
        val env = SnapshotEnv(
            screenId = "test/throw",
            device = DevicePresets.AndroidCompact,
            theme = SnapshotTheme.Dark,
        )
        var caught: IllegalStateException? = null
        var host: AndroidSnapshotHost? = null
        try {
            host = AndroidSnapshotHost(
                activity = actCtrl.get(),
                initialEnv = env,
                initialContent = {
                    LaunchedEffect(Unit) {
                        throw IllegalStateException("recomposer-boom")
                    }
                },
            )
            host.advanceFrame()
            host.captureFrame()
        } catch (e: IllegalStateException) {
            caught = e
        } finally {
            ignoreErrors { host?.close() }
        }
        assertNotNull("Expected uncaught Recomposer/LaunchedEffect exception to propagate", caught)
        assertEquals("recomposer-boom", caught?.message)
    }

    @Test
    fun unifiedTimelineCapturesMidTransitionFilmstripAndMarksOnRealAndroid() {
        val scriptFile = File(tempDir, "android_transition.json")
        val stripFile = File(tempDir, "android_strip.png")
        val midFile = File(tempDir, "android_mid.png")
        val framesDir = File(tempDir, "android_frames")

        val catalog = snapshotCatalog("AndroidTransitionApp") {
            defaultDevice = DevicePresets.AndroidCompact
            screen("transition") {
                content {
                    var opened by remember { mutableStateOf(false) }
                    val progress by animateFloatAsState(
                        targetValue = if (opened) 1f else 0f,
                        animationSpec = tween(durationMillis = 200, easing = LinearEasing),
                        label = "android_open_progress",
                    )
                    val bg = Color(red = progress, green = 0.0f, blue = 1f - progress)
                    Column(Modifier.fillMaxSize().background(bg)) {
                        Box(
                            Modifier
                                .size(140.dp, 64.dp)
                                .clickable { opened = true }
                                .testTag("trigger_btn"),
                        ) {
                            BasicText(if (opened) "OPENED" else "CLOSED")
                        }
                    }
                }
            }
        }

        scriptFile.writeText(
            """
            [
              { "t": 0.05, "type": "tap", "key": "trigger_btn", "hold": 0.02 },
              { "t": 0.07, "mark": "tapped" }
            ]
            """.trimIndent(),
        )

        val args = SnapshotArgs.parse(
            arrayOf(
                "--scene", "transition",
                "--size", "200x120",
                "--scale", "1",
                "--fps", "60",
                "--script", scriptFile.path,
                "--start", "tapped-0.07",
                "--frames", "7",
                "--every", "3",
                "--cols", "7",
                "--out", framesDir.path,
                "--strip", stripFile.path,
                "--at", "tapped+0.10",
                "--snap", midFile.path,
            ),
        )
        val outcome = SnapshotCli.execute(args, catalog, AndroidSnapshotEngine())
        assertEquals(outcome.stderr, 0, outcome.exitCode)
        assertTrue("Expected strip PNG", stripFile.isFile)
        assertTrue("Expected mid PNG", midFile.isFile)

        // Frame 0 (t=0.0, before tap) must be blue.
        val f0 = SnapshotIo.decodePng(File(framesDir, "frame_0000.png").readBytes())
        val p0 = sampleRgba(f0, 150, 90)
        assertTrue("Frame 0 should be pre-tap blue, got $p0", p0[0] < 10 && p0[2] > 240)

        // Mid-transition frame at tapped+0.10 must be interpolated purple.
        val midImg = SnapshotIo.decodePng(midFile.readBytes())
        val pMid = sampleRgba(midImg, 150, 90)
        assertTrue(
            "Mid-transition Android frame should be interpolated purple, got $pMid",
            pMid[0] in 65..195 && pMid[2] in 65..195,
        )

        // Frame 6 (t=0.30, after 200ms tween completes) must be red.
        val f6 = SnapshotIo.decodePng(File(framesDir, "frame_0006.png").readBytes())
        val p6 = sampleRgba(f6, 150, 90)
        assertTrue("Final Android strip frame should be red, got $p6", p6[0] > 240 && p6[2] < 10)
    }

    @Test
    fun dynamicAwaitKeyMarkShiftsAndUnknownMarkFailsFastOnAndroid() {
        val scriptFile = File(tempDir, "android_await_mark.json")
        val outPng = File(tempDir, "android_await_mid.png")
        val catalog = snapshotCatalog("AndroidAwaitApp") {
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
                        label = "android_ready_fade",
                    )
                    Box(Modifier.fillMaxSize().background(Color(red = 0f, green = fade, blue = 1f - fade))) {
                        if (ready) {
                            BasicText("READY", modifier = Modifier.testTag("ready_badge"))
                        }
                    }
                }
            }
        }
        scriptFile.writeText(
            """
            [
              { "t": 0.02, "type": "await_key", "key": "ready_badge", "wait": 1.0 },
              { "t": 0.02, "mark": "ready" }
            ]
            """.trimIndent(),
        )
        val outcome = SnapshotCli.execute(
            SnapshotArgs.parse(
                arrayOf(
                    "--scene", "async_card",
                    "--size", "160x100",
                    "--scale", "1",
                    "--fps", "60",
                    "--script", scriptFile.path,
                    "--at", "ready+0.10",
                    "--snap", outPng.path,
                ),
            ),
            catalog,
            AndroidSnapshotEngine(),
        )
        assertEquals(outcome.stderr, 0, outcome.exitCode)
        val img = SnapshotIo.decodePng(outPng.readBytes())
        val px = sampleRgba(img, 80, 50)
        assertTrue(
            "Expected ready+0.10 on Android after await_key to land mid-fade, got $px",
            px[1] in 65..195 && px[2] in 65..195,
        )

        val bad = SnapshotCli.execute(
            SnapshotArgs.parse(
                arrayOf(
                    "--scene", "async_card",
                    "--size", "160x100",
                    "--script", scriptFile.path,
                    "--at", "nope+0.1",
                    "--snap", File(tempDir, "never.png").path,
                ),
            ),
            catalog,
            AndroidSnapshotEngine(),
        )
        assertTrue("Expected non-zero exit code for unknown mark", bad.exitCode != 0)
        assertTrue("Expected error naming missing mark: ${bad.stderr}", bad.stderr.contains("nope"))
    }

    private fun sampleRgba(image: RgbaImage, x: Int, y: Int): List<Int> {
        val off = (y * image.width + x) * 4
        return listOf(
            image.pixels[off].toInt() and 0xFF,
            image.pixels[off + 1].toInt() and 0xFF,
            image.pixels[off + 2].toInt() and 0xFF,
            image.pixels[off + 3].toInt() and 0xFF,
        )
    }
}
