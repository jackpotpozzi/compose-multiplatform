/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.snapshot

import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.compose.ComposeBuildConfig
import org.jetbrains.compose.ComposeExtension
import org.jetbrains.compose.ComposePlugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class SnapshotPluginTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun testSnapshotExtensionDefaultsAndDslHelpers() {
        val project = ProjectBuilder.builder()
            .withName("SnapshotSample")
            .withProjectDir(tempDir)
            .build()
        project.pluginManager.apply("org.jetbrains.compose")

        val composeExt = project.extensions.getByType(ComposeExtension::class.java)
        val snapshots = composeExt.extensions.getByName("snapshots") as SnapshotExtension
        assertNotNull(snapshots)

        assertTrue(snapshots.enabled.get())
        assertTrue(snapshots.outputDir.get().asFile.endsWith(File("build/compose-snapshots")))
        assertTrue(snapshots.manifestFile.get().asFile.endsWith(File("build/compose-snapshots/manifest.json")))
        assertEquals(listOf("desktop", "android-phone"), snapshots.devices.get())
        assertEquals(listOf("dark"), snapshots.themes.get())
        assertEquals(emptyList<String>(), snapshots.screens.get())
        assertFalse(snapshots.chrome.get())
        assertTrue(snapshots.settle.get())
        assertFalse(snapshots.emitTrees.get())
        assertFalse(snapshots.emitA11yAudit.get())
        assertEquals(0.0, snapshots.diffThresholdPercent.get())
        assertFalse(snapshots.planFile.isPresent)
        assertFalse(snapshots.diffBaselineDir.isPresent)
        assertFalse(snapshots.diffOutDir.isPresent)
        assertFalse(snapshots.desktopMainClass.isPresent)
        assertFalse(snapshots.nativeExecutable.isPresent)
        assertFalse(snapshots.androidTestFilter.isPresent)
        assertEquals(emptyList<String>(), snapshots.extraArgs.get())

        val customOut = tempDir.resolve("custom-shots")
        snapshots.outputDir.set(customOut)
        assertEquals(customOut.resolve("manifest.json").canonicalFile, snapshots.manifestFile.get().asFile.canonicalFile)

        snapshots.devices("desktop", "android-phone", "android-tablet")
        snapshots.themes("dark", "light")
        snapshots.screens("home", "settings")
        snapshots.chrome.set(true)
        snapshots.emitTrees.set(true)
        snapshots.emitA11yAudit.set(true)

        assertEquals(listOf("desktop", "android-phone", "android-tablet"), snapshots.devices.get())
        assertEquals(listOf("dark", "light"), snapshots.themes.get())
        assertEquals(listOf("home", "settings"), snapshots.screens.get())
        assertTrue(snapshots.chrome.get())
        assertTrue(snapshots.emitTrees.get())
        assertTrue(snapshots.emitA11yAudit.get())

        @Suppress("DEPRECATION")
        assertEquals(
            "org.jetbrains.compose.components:components-snapshot:${ComposeBuildConfig.composeVersion}",
            ComposePlugin.CommonComponentsDependencies.snapshot,
        )

        listOf(
            GENERATE_SNAPSHOT_PLAN_TASK_NAME,
            CAPTURE_NATIVE_SNAPSHOTS_TASK_NAME,
            CAPTURE_DESKTOP_SNAPSHOTS_TASK_NAME,
            CAPTURE_ANDROID_SNAPSHOTS_TASK_NAME,
            LIST_SCREENS_TASK_NAME,
            CAPTURE_SCREENSHOTS_UMBRELLA_TASK_NAME,
        ).forEach { taskName ->
            val task = project.tasks.findByName(taskName)
            assertNotNull(task, "Expected task $taskName to be registered")
            assertEquals(SNAPSHOT_TASK_GROUP, task!!.group)
        }
    }

    @Test
    fun testJsonEscapingAndPlanGenerationTask() {
        assertEquals(
            """a\"b\\c\nd\te\u0007""",
            escapeJsonString("a\"b\\c\nd\te\u0007"),
        )

        val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
        val task = project.tasks.register("genPlan", GenerateSnapshotPlanTask::class.java).get()
        val outDir = tempDir.resolve("shots")
        val planOut = tempDir.resolve("tmp/plan.json")
        val baselineDir = tempDir.resolve("baseline")
        val diffDir = tempDir.resolve("diff")

        task.screens.set(listOf("home", "player/detail"))
        task.devices.set(listOf("desktop", "android-phone"))
        task.themes.set(listOf("dark", "light"))
        task.outputDirPath.set(outDir.path)
        task.chrome.set(true)
        task.settle.set(true)
        task.emitTrees.set(true)
        task.emitA11yAudit.set(true)
        task.diffBaselineDirPath.set(baselineDir.path)
        task.diffOutDirPath.set(diffDir.path)
        task.diffThresholdPercent.set(0.5)
        task.skipGeneration.set(false)
        task.planOutputFile.set(planOut)

        task.generatePlan()

        val json = planOut.readText(Charsets.UTF_8)
        assertTrue(json.contains("\"defaults\": {"))
        assertFalse(json.contains("\"allScreens\""))
        assertFalse(json.contains("\"outDir\""))
        assertTrue(json.contains("\"chrome\": true"))
        assertTrue(json.contains("\"settle\": true"))
        assertTrue(json.contains("\"diffThreshold\": 0.5"))
        assertTrue(json.contains("\"scene\": \"home\""))
        assertTrue(json.contains("\"scene\": \"player/detail\""))
        assertTrue(json.contains("home__desktop__dark.png"))
        assertTrue(json.contains("player-detail__android-phone__light.png"))
        assertTrue(json.contains("home__desktop__dark.tree.json"))
        assertTrue(json.contains("home__desktop__dark.a11y.json"))
        assertEquals(8, Regex("\"scene\":").findAll(json).count())

        val discovered = extractScreenIdsFromListScenesJson(
            """
            {
              "appName": "Smoke",
              "screens": [
                { "id": "home", "fullPath": "home", "title": "Home" },
                { "id": "mobile-card", "fullPath": "mobile/mobile-card", "title": "Mobile Card" }
              ]
            }
            """.trimIndent()
        )
        assertEquals(listOf("home", "mobile/mobile-card"), discovered)

        val discoveredFallback = extractScreenIdsFromListScenesJson(
            """{"screens":[{"id":"alpha"},{"id":"beta"}]}"""
        )
        assertEquals(listOf("alpha", "beta"), discoveredFallback)

        val autoPlanJson = buildSnapshotPlanJson(
            screens = discovered,
            devices = listOf("desktop", "android-tablet"),
            themes = listOf("dark"),
            outputDir = outDir,
            chrome = false,
            settle = true,
            emitTrees = false,
            emitA11yAudit = false,
        )
        assertTrue(autoPlanJson.contains("\"scene\": \"home\""))
        assertTrue(autoPlanJson.contains("\"scene\": \"mobile/mobile-card\""))
        assertTrue(autoPlanJson.contains("home__desktop__dark.png"))
        assertTrue(autoPlanJson.contains("mobile-mobile-card__android-tablet__dark.png"))
        assertEquals(4, Regex("\"scene\":").findAll(autoPlanJson).count())
    }

    @Test
    fun testBuildSnapshotCliArgsModesAndOverrides() {
        val outDir = tempDir.resolve("out")
        val manifest = outDir.resolve("manifest.json")
        val configuredPlan = tempDir.resolve("custom-plan.json")
        val generatedPlan = tempDir.resolve("generated-plan.json")
        val baseline = tempDir.resolve("baseline")
        val diffOut = tempDir.resolve("diff-out")

        // Default plan mode prefers configuredPlanFile over generatedPlanFile
        val defaultPlanArgs = buildSnapshotCliArgs(
            SnapshotInvocationSpec(
                outputDir = outDir,
                manifestFile = manifest,
                configuredPlanFile = configuredPlan,
                generatedPlanFile = generatedPlan,
                devices = listOf("desktop"),
                themes = listOf("dark"),
                chrome = true,
                settle = true,
                emitTrees = false,
                emitA11yAudit = false,
                diffBaselineDir = baseline,
                diffOutDir = diffOut,
                diffThresholdPercent = 1.25,
                extraArgs = listOf("--verbose"),
            )
        )
        assertTrue(defaultPlanArgs.containsAll(listOf("--plan", configuredPlan.path)))
        assertTrue(defaultPlanArgs.containsAll(listOf("--out", outDir.path)))
        assertTrue(defaultPlanArgs.containsAll(listOf("--manifest", manifest.path)))
        assertTrue(defaultPlanArgs.contains("--chrome"))
        assertTrue(defaultPlanArgs.contains("--settle"))
        assertTrue(defaultPlanArgs.containsAll(listOf("--diff-baseline", baseline.path)))
        assertTrue(defaultPlanArgs.containsAll(listOf("--diff-out", diffOut.path)))
        assertTrue(defaultPlanArgs.containsAll(listOf("--diff-threshold", "1.25")))
        assertEquals("--verbose", defaultPlanArgs.last())

        // Override plan wins over configured plan
        val overridePlanPath = tempDir.resolve("override-plan.json").path
        val overridePlanArgs = buildSnapshotCliArgs(
            SnapshotInvocationSpec(
                outputDir = outDir,
                manifestFile = manifest,
                configuredPlanFile = configuredPlan,
                generatedPlanFile = generatedPlan,
                devices = listOf("desktop"),
                themes = listOf("dark"),
                chrome = false,
                settle = true,
                emitTrees = false,
                emitA11yAudit = false,
                diffBaselineDir = null,
                diffOutDir = null,
                diffThresholdPercent = 0.0,
                extraArgs = emptyList(),
                overridePlan = overridePlanPath,
                overrideChrome = "true",
            )
        )
        assertTrue(overridePlanArgs.containsAll(listOf("--plan", overridePlanPath)))
        assertTrue(overridePlanArgs.contains("--chrome"))

        // Single-shot mode with screen/device/theme/crop/tree/a11y/out(.png)
        val explicitPng = tempDir.resolve("shots/hero.png").path
        val singleShotArgs = buildSnapshotCliArgs(
            SnapshotInvocationSpec(
                outputDir = outDir,
                manifestFile = manifest,
                configuredPlanFile = configuredPlan,
                generatedPlanFile = generatedPlan,
                devices = listOf("desktop"),
                themes = listOf("dark"),
                chrome = false,
                settle = true,
                emitTrees = false,
                emitA11yAudit = true,
                diffBaselineDir = null,
                diffOutDir = null,
                diffThresholdPercent = 0.0,
                extraArgs = emptyList(),
                overrideScreen = "mobile-card",
                overrideDevice = "android-phone",
                overrideTheme = "light",
                overrideOut = explicitPng,
                overrideChrome = "true",
                overrideTree = "true",
                overrideCrop = "10,20,300,200",
            )
        )
        assertFalse(singleShotArgs.contains("--plan"))
        assertTrue(singleShotArgs.containsAll(listOf("--scene", "mobile-card")))
        assertTrue(singleShotArgs.containsAll(listOf("--device", "android-phone")))
        assertTrue(singleShotArgs.containsAll(listOf("--theme", "light")))
        assertTrue(singleShotArgs.containsAll(listOf("--snap", explicitPng)))
        assertTrue(singleShotArgs.contains("--chrome"))
        assertTrue(singleShotArgs.contains("--tree"))
        assertTrue(singleShotArgs.contains("--a11y-audit"))
        assertTrue(singleShotArgs.containsAll(listOf("--crop", "10,20,300,200")))

        // Script + strip mode with chrome=false overriding extension true
        val scriptPath = tempDir.resolve("flow.json").path
        val scriptArgs = buildSnapshotCliArgs(
            SnapshotInvocationSpec(
                outputDir = outDir,
                manifestFile = manifest,
                configuredPlanFile = null,
                generatedPlanFile = generatedPlan,
                devices = listOf("desktop"),
                themes = listOf("dark"),
                chrome = true,
                settle = false,
                emitTrees = false,
                emitA11yAudit = false,
                diffBaselineDir = null,
                diffOutDir = null,
                diffThresholdPercent = 0.0,
                extraArgs = emptyList(),
                overrideScreen = "home",
                overrideScript = scriptPath,
                overrideStrip = "true",
                overrideChrome = "false",
            )
        )
        assertTrue(scriptArgs.containsAll(listOf("--script", scriptPath)))
        assertTrue(scriptArgs.containsAll(listOf("--scene", "home")))
        assertTrue(scriptArgs.contains("--strip"))
        assertFalse(scriptArgs.contains("--chrome"))
        assertFalse(scriptArgs.contains("--settle"))
    }

    @Test
    fun testAndroidSnapshotSystemProperties() {
        val outDir = tempDir.resolve("android-out")
        val planFile = tempDir.resolve("android-plan.json")
        val manifest = outDir.resolve("manifest.json")

        val props = buildAndroidSnapshotSystemProperties(
            SnapshotInvocationSpec(
                outputDir = outDir,
                manifestFile = manifest,
                configuredPlanFile = planFile,
                generatedPlanFile = null,
                devices = listOf("android-phone"),
                themes = listOf("dark"),
                chrome = false,
                settle = true,
                emitTrees = true,
                emitA11yAudit = true,
                diffBaselineDir = tempDir.resolve("base"),
                diffOutDir = tempDir.resolve("diff"),
                diffThresholdPercent = 0.2,
                extraArgs = emptyList(),
                overrideChrome = "true",
                overrideTree = "custom-tree.json",
                overrideCrop = "hero_card",
                overrideScript = "tap.json",
                overrideStrip = "strip.png",
            )
        )

        assertFalse(props.containsKey(SNAPSHOT_PROP_PLAN), "Script mode should not inject default plan")
        assertEquals(outDir.path, props[SNAPSHOT_PROP_OUT])
        assertEquals("true", props[SNAPSHOT_PROP_CHROME])
        assertEquals("custom-tree.json", props[SNAPSHOT_PROP_TREE])
        assertEquals("hero_card", props[SNAPSHOT_PROP_CROP])
        assertEquals("tap.json", props[SNAPSHOT_PROP_SCRIPT])
        assertEquals("strip.png", props[SNAPSHOT_PROP_STRIP])
        assertEquals("true", props["compose.snapshot.a11yAudit"])
        assertEquals(manifest.path, props["compose.snapshot.manifest"])
        assertEquals("0.2", props["compose.snapshot.diffThreshold"])

        val singleShotProps = buildAndroidSnapshotSystemProperties(
            SnapshotInvocationSpec(
                outputDir = outDir,
                manifestFile = manifest,
                configuredPlanFile = planFile,
                generatedPlanFile = null,
                devices = listOf("android-phone"),
                themes = listOf("dark"),
                chrome = true,
                settle = true,
                emitTrees = false,
                emitA11yAudit = false,
                diffBaselineDir = null,
                diffOutDir = null,
                diffThresholdPercent = 0.0,
                extraArgs = emptyList(),
                overrideScreen = "home",
                overrideDevice = "pixel-9",
                overrideTheme = "light",
            )
        )
        assertFalse(singleShotProps.containsKey(SNAPSHOT_PROP_PLAN))
        assertEquals("home", singleShotProps[SNAPSHOT_PROP_SCREEN])
        assertEquals("pixel-9", singleShotProps[SNAPSHOT_PROP_DEVICE])
        assertEquals("light", singleShotProps[SNAPSHOT_PROP_THEME])
        assertEquals("true", singleShotProps[SNAPSHOT_PROP_CHROME])

        val implicitAllScreensProps = buildAndroidSnapshotSystemProperties(
            SnapshotInvocationSpec(
                outputDir = outDir,
                manifestFile = manifest,
                configuredPlanFile = null,
                generatedPlanFile = tempDir.resolve("missing-plan.json"),
                devices = listOf("android-phone"),
                themes = listOf("dark"),
                chrome = true,
                settle = true,
                emitTrees = false,
                emitA11yAudit = false,
                diffBaselineDir = null,
                diffOutDir = null,
                diffThresholdPercent = 0.0,
                extraArgs = emptyList(),
            ),
            hasExplicitScreens = false,
        )
        assertFalse(
            implicitAllScreensProps.containsKey(SNAPSHOT_PROP_PLAN),
            "Should omit generated plan path when screens list is empty",
        )
        assertEquals(outDir.path, implicitAllScreensProps[SNAPSHOT_PROP_OUT])
    }

    @Test
    fun testExtractScreenIdsIgnoresNestedAndTextFields() {
        val json = """
            {
              "id": "root-id",
              "fullPath": "root/ignored",
              "metadata": { "id": "meta-id", "fullPath": "meta/ignored" },
              "screens": [
                {
                  "id": "home",
                  "fullPath": "main/home",
                  "title": "Demo {\"id\": \"title-id\", \"fullPath\": \"title/ignored\"}",
                  "description": "Mentions \"id\": \"desc-id\" and \"fullPath\": \"desc/ignored\"",
                  "extraParams": {
                    "id": "param-id",
                    "fullPath": "param/ignored",
                    "nested": [{ "id": "deep-id", "fullPath": "deep/ignored" }]
                  }
                },
                {
                  "id": "settings-fallback",
                  "fullPath": null,
                  "extraParams": { "fullPath": "param/should-not-win" }
                },
                {
                  "id": "blank-fallback",
                  "fullPath": "   "
                },
                {
                  "id": "escaped",
                  "fullPath": "cat\/sub\\item \"q\" \u0041"
                },
                null,
                42,
                "not-an-object"
              ]
            }
        """.trimIndent()

        assertEquals(
            listOf("main/home", "settings-fallback", "blank-fallback", "cat/sub\\item \"q\" A"),
            extractScreenIdsFromListScenesJson(json),
        )
        assertEquals(emptyList<String>(), extractScreenIdsFromListScenesJson("""{"screens":[{"id":"unterminated"""))
        assertEquals(emptyList<String>(), extractScreenIdsFromListScenesJson("""{"screens":"not-an-array"}"""))
        assertEquals(emptyList<String>(), extractScreenIdsFromListScenesJson("""{}"""))
    }

    @Test
    fun testDistinctAutoPlanPathsAndValidation() {
        val project = ProjectBuilder.builder()
            .withName("SnapshotAutoPlan")
            .withProjectDir(tempDir)
            .build()
        project.pluginManager.apply("org.jetbrains.compose")

        val genTask = project.tasks.getByName(GENERATE_SNAPSHOT_PLAN_TASK_NAME) as GenerateSnapshotPlanTask
        val nativeTask = project.tasks.getByName(CAPTURE_NATIVE_SNAPSHOTS_TASK_NAME) as ComposeCaptureNativeSnapshotsTask
        val desktopTask = project.tasks.getByName(CAPTURE_DESKTOP_SNAPSHOTS_TASK_NAME) as ComposeCaptureDesktopSnapshotsTask

        val genPlan = genTask.planOutputFile.get().asFile.canonicalFile
        val nativeAutoPlan = nativeTask.autoPlanFile.get().asFile.canonicalFile
        val desktopAutoPlan = desktopTask.autoPlanFile.get().asFile.canonicalFile

        assertNotEquals(nativeAutoPlan, desktopAutoPlan)
        assertNotEquals(nativeAutoPlan, genPlan)
        assertNotEquals(desktopAutoPlan, genPlan)

        val nativeSpec = nativeTask.toInvocationSpec()
        val desktopSpec = desktopTask.toInvocationSpec()
        val writtenNative = nativeTask.writeAutoDiscoveredPlan(nativeSpec, listOf("home"))
        val writtenDesktop = desktopTask.writeAutoDiscoveredPlan(desktopSpec, listOf("settings"))

        assertEquals(nativeAutoPlan, writtenNative.canonicalFile)
        assertEquals(desktopAutoPlan, writtenDesktop.canonicalFile)
        assertFalse(genPlan.exists(), "Auto-discovery must not write to GenerateSnapshotPlanTask's plan.json")
        assertTrue(writtenNative.readText(Charsets.UTF_8).contains("\"scene\": \"home\""))
        assertTrue(writtenDesktop.readText(Charsets.UTF_8).contains("\"scene\": \"settings\""))

        // Reject .png file path when generating a multi-shot plan
        assertThrows(GradleException::class.java) {
            nativeTask.writeAutoDiscoveredPlan(
                nativeSpec.copy(overrideOut = tempDir.resolve("shot.png").path),
                listOf("home"),
            )
        }

        // Override output directory applies to GenerateSnapshotPlanTask
        val overrideDir = tempDir.resolve("override-shots")
        val planOut = tempDir.resolve("tmp/override-plan.json")
        genTask.screens.set(listOf("home"))
        genTask.devices.set(listOf("desktop"))
        genTask.themes.set(listOf("dark"))
        genTask.outputDirPath.set(tempDir.resolve("default-shots").path)
        genTask.overrideOut.set(overrideDir.path)
        genTask.planOutputFile.set(planOut)
        genTask.generatePlan()

        val overridePlanJson = planOut.readText(Charsets.UTF_8)
        val expectedOutPath = overrideDir.resolve("home__desktop__dark.png").path.replace('\\', '/')
        assertTrue(overridePlanJson.contains(expectedOutPath), "Expected $expectedOutPath in $overridePlanJson")

        genTask.overrideOut.set(tempDir.resolve("single.png").path)
        assertThrows(GradleException::class.java) {
            genTask.generatePlan()
        }

        // Validate diffThresholdPercent rejects NaN, Infinity, and negatives
        listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.1).forEach { bad ->
            assertThrows(GradleException::class.java) {
                buildSnapshotPlanJson(
                    screens = listOf("home"),
                    devices = listOf("desktop"),
                    themes = listOf("dark"),
                    outputDir = overrideDir,
                    chrome = false,
                    settle = true,
                    emitTrees = false,
                    emitA11yAudit = false,
                    diffThresholdPercent = bad,
                )
            }
        }
    }
}
