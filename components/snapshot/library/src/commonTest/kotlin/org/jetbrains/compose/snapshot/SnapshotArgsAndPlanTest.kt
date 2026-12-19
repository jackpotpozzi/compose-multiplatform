package org.jetbrains.compose.snapshot

import androidx.compose.ui.unit.LayoutDirection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SnapshotArgsAndPlanTest {
    private val sampleCatalog = snapshotCatalog("DemoApp") {
        screen("Feed", group = "Home", title = "Home Feed", defaultDevice = DevicePresets.AndroidPhone) {
            variant("compact", device = DevicePresets.AndroidCompact)
            variant("light-rtl", theme = SnapshotTheme.Light, layoutDirection = LayoutDirection.Rtl)
            tag("main", "mobile")
            content { }
        }
        screen("Settings", group = "Account", defaultTheme = SnapshotTheme.Light) {
            content { }
        }
    }

    @Test
    fun parsesAllFlagFormsAndAliases() {
        val args = SnapshotArgs.parse(
            arrayOf(
                "--snap=out.png",
                "--screen", "Feed",
                "--variant=2",
                "--device", "pixel-9",
                "--size=400x800",
                "--scale", "2.5",
                "--theme=amoled",
                "--rtl",
                "--locale", "ar-SA",
                "--text-scale=1.5",
                "--prefer", "reduce-motion,increase_contrast",
                "--safe-area=36,0,24,0",
                "--keyboard-inset=280",
                "--chrome",
                "--at", "1.25",
                "--settle",
                "--fps=30",
                "--frames", "12",
                "--start=0.5",
                "--every", "2",
                "--max-duration", "5.0",
                "--out=frames",
                "--strip=strip.png",
                "--cols=4",
                "--crop", "hero_card",
                "--crop=10,20,100,50",
                "--tree=tree.json",
                "--tree-at", "0.25,0.75",
                "--a11y-audit=audit.json",
                "--script=flow.json",
                "--manifest=manifest.json",
                "--diff-baseline=base",
                "--diff-out=diff",
                "--diff-threshold=0.5",
                "--json",
                "--inspect-socket=pipe://demo",
                "--param", "user=alice",
                "--unknown-app-flag",
                "--",
                "--snap", "ignored-after-double-dash.png",
            )
        )
        assertTrue(args.isHeadlessCommand)
        assertEquals("out.png", args.snap)
        assertEquals("Feed", args.scene)
        assertEquals("2", args.variant)
        assertEquals("pixel-9", args.device)
        assertEquals(400f to 800f, args.sizeDp)
        assertEquals(2.5f, args.scale)
        assertEquals("amoled", args.theme)
        assertEquals(LayoutDirection.Rtl, args.layoutDirection)
        assertEquals("ar-SA", args.locale)
        assertEquals(1.5f, args.textScale)
        assertEquals(AccessibilityPreferences(reduceMotion = true, increaseContrast = true), args.prefer)
        assertEquals(SnapshotInsetsDp(36f, 0f, 24f, 0f), args.safeArea)
        assertEquals(280f, args.keyboardInsetDp)
        assertTrue(args.chrome)
        assertEquals(1.25, args.atSeconds)
        assertTrue(args.settle)
        assertEquals(30.0, args.fps)
        assertEquals(12, args.frames)
        assertEquals(0.5, args.startSeconds)
        assertEquals(2, args.every)
        assertEquals(5.0, args.maxDurationSeconds)
        assertEquals("frames", args.outDir)
        assertEquals("strip.png", args.stripPath)
        assertEquals(4, args.cols)
        assertEquals(listOf(CropSpec.ByKey("hero_card"), CropSpec.ByRectDp(10f, 20f, 100f, 50f)), args.crops)
        assertEquals("tree.json", args.treePath)
        assertEquals(listOf(0.25, 0.75), args.treeAtSeconds)
        assertEquals("audit.json", args.a11yAuditPath)
        assertEquals("flow.json", args.scriptPath)
        assertEquals("manifest.json", args.manifestPath)
        assertEquals("base", args.diffBaselineDir)
        assertEquals("diff", args.diffOutDir)
        assertEquals(0.5, args.diffThresholdPercent)
        assertTrue(args.json)
        assertEquals("pipe://demo", args.inspectSocket)
        assertEquals(mapOf("user" to "alice"), args.params)
        assertEquals(listOf("--unknown-app-flag", "--snap", "ignored-after-double-dash.png"), args.extraArgs)
        assertTrue(SnapshotArgs.helpText().contains("--snap"))
        assertFalse(SnapshotArgs.parse(arrayOf("--app-only")).isHeadlessCommand)
    }

    @Test
    fun parsesPlanObjectAndSortsPairedAtOutArrays() {
        val json = """
            {
              "defaults": {
                "device": "pixel-9",
                "theme": "dark",
                "fps": 60,
                "prefer": ["reduce-motion"]
              },
              "shots": [
                {
                  "screen": "Feed",
                  "variant": 1,
                  "at": [1.0, 0.0, 0.5],
                  "out": ["f1.png", "f0.png", "f05.png"],
                  "text_scale": 1.25
                },
                {
                  "story": "Account/Settings",
                  "theme": "daylight",
                  "out": "settings.png"
                }
              ]
            }
        """.trimIndent()
        val shots = SnapshotPlanParser.parse(json, SnapshotArgs(), sampleCatalog)
        assertEquals(4, shots.size)
        // First 3 sorted stably ascending by `at`.
        assertEquals(listOf(0.0, 0.5, 1.0), shots.take(3).map { it.atSeconds })
        assertEquals(listOf("f0.png", "f05.png", "f1.png"), shots.take(3).map { it.outPath })
        assertEquals("compact", shots[0].variant)
        assertEquals(30, shots[1].targetFrame)
        assertEquals(1.25f, shots[0].fontScale)
        assertTrue(shots[0].preferences.reduceMotion)
        assertEquals("Account/Settings", shots[3].screenId)
        assertFalse(shots[3].theme.isDark)
    }

    @Test
    fun parsesTopLevelPlanArrayAndValidatesErrors() {
        val validArray = """[{"scene":"Feed","out":"feed.png"}]"""
        val shots = SnapshotPlanParser.parse(validArray, SnapshotArgs(), sampleCatalog)
        assertEquals(1, shots.size)
        assertEquals("Home/Feed", shots[0].screenId)

        // Unknown field
        assertFailsWith<IllegalArgumentException> {
            SnapshotPlanParser.parse("""[{"scene":"Feed","out":"a.png","bogus":1}]""", SnapshotArgs(), sampleCatalog)
        }
        // Unknown screen
        assertFailsWith<IllegalArgumentException> {
            SnapshotPlanParser.parse("""[{"scene":"Nope","out":"a.png"}]""", SnapshotArgs(), sampleCatalog)
        }
        // Out-of-bounds text_scale
        assertFailsWith<IllegalArgumentException> {
            SnapshotPlanParser.parse("""[{"scene":"Feed","out":"a.png","text_scale":9.0}]""", SnapshotArgs(), sampleCatalog)
        }
        // Mismatched at/out lengths
        assertFailsWith<IllegalArgumentException> {
            SnapshotPlanParser.parse("""[{"scene":"Feed","at":[0,1],"out":["a.png"]}]""", SnapshotArgs(), sampleCatalog)
        }
        // Excessive frames (at * fps > 1_000_000)
        assertFailsWith<IllegalArgumentException> {
            SnapshotPlanParser.parse("""[{"scene":"Feed","at":1000,"fps":2000,"out":"a.png"}]""", SnapshotArgs(), sampleCatalog)
        }
    }

    @Test
    fun catalogResolvesSuffixVariantsAndManifest() {
        assertNotNull(sampleCatalog.findScreen("Feed"))
        assertNotNull(sampleCatalog.findScreen("home/feed"))
        assertNull(sampleCatalog.findScreen("Unknown"))
        assertEquals("light-rtl", sampleCatalog.resolveVariant(sampleCatalog.screens[0], "2")?.name)
        assertEquals("compact", sampleCatalog.resolveVariant(sampleCatalog.screens[0], "COMPACT")?.name)
        assertFailsWith<IllegalArgumentException> {
            sampleCatalog.resolveVariant(sampleCatalog.screens[0], "9")
        }
        val manifest = sampleCatalog.toManifestJson()
        assertEquals("DemoApp", manifest["appName"]?.asStringOrNull())
        assertEquals(2, manifest["screens"]?.asArrayOrNull()?.items?.size)
    }

    @Test
    fun themeParsingMatchesRules() {
        assertTrue(SnapshotTheme.parse("dark").isDark)
        assertTrue(SnapshotTheme.parse("amoled").isDark)
        assertTrue(SnapshotTheme.parse("midnight").isDark)
        assertTrue(SnapshotTheme.parse("night").isDark)
        assertFalse(SnapshotTheme.parse("light").isDark)
        assertFalse(SnapshotTheme.parse("daylight").isDark)
        assertFalse(SnapshotTheme.parse("day").isDark)
        assertTrue(SnapshotTheme.parse("warm-day").isDark.not())
        assertTrue(SnapshotTheme.parse("solarized_light").isDark.not())
        assertTrue(SnapshotTheme.parse("highlight").isDark)
        assertTrue(SnapshotTheme.parse("holiday-dark").isDark)
        assertTrue(SnapshotTheme.parse("obsidian").isDark)
    }

    @Test
    fun validatesArgsAndPlanEdgeCases() {
        // Manifest-only marks headless command.
        assertTrue(SnapshotArgs.parse(arrayOf("--manifest=out.json")).isHeadlessCommand)

        // Mutually exclusive flags rejected.
        assertFailsWith<IllegalArgumentException> {
            SnapshotArgs.parse(arrayOf("--plan=p.json", "--script=s.json"))
        }
        assertFailsWith<IllegalArgumentException> {
            SnapshotArgs.parse(arrayOf("--rtl", "--ltr"))
        }

        // Empty segments in --prefer and --tree-at rejected.
        assertFailsWith<IllegalArgumentException> { SnapshotArgs.parsePrefer("reduce-motion,") }
        assertFailsWith<IllegalArgumentException> { SnapshotArgs.parsePrefer(",reduce-motion") }
        assertFailsWith<IllegalArgumentException> { SnapshotArgs.parse(arrayOf("--tree-at=0.1,,0.5")) }

        // "none" resets earlier --prefer flags.
        val resetArgs = SnapshotArgs.parse(arrayOf("--prefer=reduce-motion,increase-contrast", "--prefer=none"))
        assertEquals(AccessibilityPreferences(), resetArgs.prefer)
        val resetThenSet = SnapshotArgs.parse(arrayOf("--prefer=reduce-motion", "--prefer=none,increase-contrast"))
        assertEquals(AccessibilityPreferences(increaseContrast = true), resetThenSet.prefer)

        // Crop key: prefix, comma-containing keys, and bounds cap.
        assertEquals(CropSpec.ByKey("1,2,3,4"), SnapshotArgs.parseCrop("key:1,2,3,4"))
        assertEquals(CropSpec.ByKey("Price: 1,234"), SnapshotArgs.parseCrop("Price: 1,234"))
        assertEquals(CropSpec.ByKey("1,2,3"), SnapshotArgs.parseCrop("1,2,3"))
        assertFailsWith<IllegalArgumentException> { SnapshotArgs.parseCrop("key:") }
        assertFailsWith<IllegalArgumentException> { SnapshotArgs.parseCrop("0,0,20000,10") }

        // Lower bounds enforced.
        assertFailsWith<IllegalArgumentException> { SnapshotArgs.parse(arrayOf("--scale=0.001")) }
        assertFailsWith<IllegalArgumentException> { SnapshotArgs.parse(arrayOf("--size=0.5x100")) }

        // Plan: arrays disallowed in defaults, duplicate alias fields rejected, JsonNull in params rejected.
        assertFailsWith<IllegalArgumentException> {
            SnapshotPlanParser.parse(
                """{"defaults":{"at":[0,1]},"shots":[{"scene":"Feed","out":"a.png"}]}""",
                SnapshotArgs(),
                sampleCatalog,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            SnapshotPlanParser.parse(
                """{"defaults":{"out":["a.png"]},"shots":[{"scene":"Feed","out":"b.png"}]}""",
                SnapshotArgs(),
                sampleCatalog,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            SnapshotPlanParser.parse(
                """[{"scene":"Feed","out":"a.png","text_scale":1.2,"textScale":1.5}]""",
                SnapshotArgs(),
                sampleCatalog,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            SnapshotPlanParser.parse(
                """[{"scene":"Feed","out":"a.png","params":{"token":null}}]""",
                SnapshotArgs(),
                sampleCatalog,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            SnapshotPlanParser.parse(
                """[{"scene":"Feed","out":"a.png","scale":0.005}]""",
                SnapshotArgs(),
                sampleCatalog,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            SnapshotPlanParser.parse(
                """[{"scene":"Feed","out":"a.png","size":[0.5,100]}]""",
                SnapshotArgs(),
                sampleCatalog,
            )
        }

        // Duplicate screen ids must not silently return the first match; numeric variant name beats index.
        val dupCatalog = snapshotCatalog("DupApp") {
            screen("Settings", group = "A") {
                variant("2", theme = SnapshotTheme.Dark)
                variant("second", theme = SnapshotTheme.Light)
                content { }
            }
            screen("Settings", group = "B") {
                content { }
            }
        }
        assertNull(dupCatalog.findScreen("Settings"))
        assertNotNull(dupCatalog.findScreen("A/Settings"))
        assertEquals("2", dupCatalog.resolveVariant(dupCatalog.screens[0], "2")?.name)
    }

    @Test
    fun parsesSymbolicMarkTimeSpecsInCliAndPlans() {
        assertEquals(SnapshotTimeSpec.Seconds(0.25), SnapshotTimeSpec.parse("0.25", "at"))
        assertEquals(SnapshotTimeSpec.Seconds(0.25), SnapshotTimeSpec.parse("0.25s", "at"))
        assertEquals(SnapshotTimeSpec.MarkOffset("opened", 0.0), SnapshotTimeSpec.parse("opened", "at"))
        assertEquals(SnapshotTimeSpec.MarkOffset("opened", 0.12), SnapshotTimeSpec.parse("opened+0.12", "at"))
        assertEquals(SnapshotTimeSpec.MarkOffset("opened", 0.12), SnapshotTimeSpec.parse("opened+0.12s", "at"))
        assertEquals(SnapshotTimeSpec.MarkOffset("nav.open", -0.05), SnapshotTimeSpec.parse("nav.open-0.05", "at"))

        assertFailsWith<IllegalArgumentException> { SnapshotTimeSpec.parse("-0.1", "at") }
        assertFailsWith<IllegalArgumentException> { SnapshotTimeSpec.parse("-0.0", "at") }
        assertFailsWith<IllegalArgumentException> { SnapshotTimeSpec.parse("1.0f", "at") }
        assertFailsWith<IllegalArgumentException> { SnapshotTimeSpec.parse("0.5 s", "at") }
        assertFailsWith<IllegalArgumentException> { SnapshotTimeSpec.parse("", "at") }
        assertFailsWith<IllegalArgumentException> { SnapshotTimeSpec.parse("opened+-0.1", "at") }
        assertFailsWith<IllegalArgumentException> { SnapshotTimeSpec.parse("123bad+0.1", "at") }

        // Overriding a default numeric `at` with a mark clears inherited numeric `atSeconds`.
        val overridePlan = SnapshotPlanParser.parse(
            """{"defaults":{"at":5.0,"start":2.0},"shots":[{"screen":"Feed","script":"s.json","at":"opened","start":"opened","out":"a.png"}]}""",
            SnapshotArgs(),
            sampleCatalog,
        )
        assertEquals(0.0, overridePlan[0].atSeconds)
        assertEquals("opened", overridePlan[0].atSpec)
        assertEquals(0.0, overridePlan[0].startSeconds)
        assertEquals("opened", overridePlan[0].startSpec)

        val cli = SnapshotArgs.parse(
            arrayOf(
                "--scene", "Feed",
                "--at", "opened+0.12",
                "--start", "opened-0.05",
                "--tree-at", "opened,opened+0.2",
                "--snap", "mid.png",
            )
        )
        assertEquals("opened+0.12", cli.atSpec)
        assertNull(cli.atSeconds)
        assertEquals("opened-0.05", cli.startSpec)
        assertEquals(listOf("opened", "opened+0.2"), cli.treeAtSpecs)

        val planJson = """
            [
              {
                "screen": "Feed",
                "script": "flow.json",
                "at": ["opened", "opened+0.12"],
                "out": ["at_open.png", "at_mid.png"],
                "start": "opened-0.05",
                "tree_at": ["opened", 0.5]
              }
            ]
        """.trimIndent()
        val shots = SnapshotPlanParser.parse(planJson, SnapshotArgs(), sampleCatalog)
        assertEquals(2, shots.size)
        assertEquals("opened", shots[0].atSpec)
        assertTrue(shots[0].hasExplicitAt)
        assertEquals("at_open.png", shots[0].outPath)
        assertEquals("opened+0.12", shots[1].atSpec)
        assertEquals("at_mid.png", shots[1].outPath)
        assertEquals("opened-0.05", shots[0].startSpec)
        assertEquals(listOf("opened", "0.5"), shots[0].treeAtSpecs)
    }
}
