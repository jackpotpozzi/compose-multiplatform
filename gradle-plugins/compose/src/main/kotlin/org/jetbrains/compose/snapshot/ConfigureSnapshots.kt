/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.snapshot

import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.tasks.testing.Test
import org.jetbrains.compose.internal.KOTLIN_JVM_PLUGIN_ID
import org.jetbrains.compose.internal.javaSourceSets
import org.jetbrains.compose.internal.utils.OS
import org.jetbrains.compose.internal.utils.currentOS
import org.jetbrains.compose.resources.copyComposeResourcesNativeTaskName
import org.jetbrains.compose.resources.stageSkikoNativeRuntimeTaskName
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.Executable
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType
import org.jetbrains.kotlin.gradle.targets.jvm.KotlinJvmTarget
import org.jetbrains.kotlin.konan.target.Family

internal const val GENERATE_SNAPSHOT_PLAN_TASK_NAME = "composeGenerateSnapshotPlan"
internal const val CAPTURE_NATIVE_SNAPSHOTS_TASK_NAME = "composeCaptureNativeSnapshots"
internal const val CAPTURE_DESKTOP_SNAPSHOTS_TASK_NAME = "composeCaptureDesktopScreenshots"
internal const val CAPTURE_ANDROID_SNAPSHOTS_TASK_NAME = "composeCaptureAndroidScreenshots"
internal const val LIST_SCREENS_TASK_NAME = "composeListScreens"
internal const val CAPTURE_SCREENSHOTS_UMBRELLA_TASK_NAME = "composeCaptureScreenshots"

private val SNAPSHOT_OVERRIDE_PROPERTIES = listOf(
    SNAPSHOT_PROP_SCREEN,
    SNAPSHOT_PROP_DEVICE,
    SNAPSHOT_PROP_THEME,
    SNAPSHOT_PROP_PLAN,
    SNAPSHOT_PROP_OUT,
    SNAPSHOT_PROP_CHROME,
    SNAPSHOT_PROP_TREE,
    SNAPSHOT_PROP_CROP,
    SNAPSHOT_PROP_SCRIPT,
    SNAPSHOT_PROP_STRIP,
)

internal fun Project.configureComposeSnapshots(extension: SnapshotExtension) {
    val generatedPlanFile = layout.buildDirectory.file("compose/tmp/snapshots/plan.json")
    val nativeAutoPlanFile = layout.buildDirectory.file("compose/tmp/snapshots/native-auto-plan.json")
    val desktopAutoPlanFile = layout.buildDirectory.file("compose/tmp/snapshots/desktop-auto-plan.json")

    val hasSingleShotOrScriptOverride = listOf(
        SNAPSHOT_PROP_SCREEN,
        SNAPSHOT_PROP_DEVICE,
        SNAPSHOT_PROP_THEME,
        SNAPSHOT_PROP_CROP,
        SNAPSHOT_PROP_STRIP,
        SNAPSHOT_PROP_SCRIPT,
    ).fold(providers.provider { false }) { acc, prop ->
        acc.zip(providers.gradleProperty(prop).map { it.isNotBlank() }.orElse(false)) { a, b -> a || b }
    }

    val generatePlanTask = tasks.register(
        GENERATE_SNAPSHOT_PLAN_TASK_NAME,
        GenerateSnapshotPlanTask::class.java,
    ) { task ->
        task.group = SNAPSHOT_TASK_GROUP
        task.description = "Generates a Compose snapshot batch plan JSON from screens × devices × themes."
        task.screens.set(extension.screens)
        task.devices.set(extension.devices)
        task.themes.set(extension.themes)
        task.outputDirPath.set(extension.outputDir.map { it.asFile.path })
        task.overrideOut.set(providers.gradleProperty(SNAPSHOT_PROP_OUT))
        task.chrome.set(extension.chrome)
        task.settle.set(extension.settle)
        task.emitTrees.set(extension.emitTrees)
        task.emitA11yAudit.set(extension.emitA11yAudit)
        task.diffBaselineDirPath.set(extension.diffBaselineDir.map { it.asFile.path })
        task.diffOutDirPath.set(extension.diffOutDir.map { it.asFile.path })
        task.diffThresholdPercent.set(extension.diffThresholdPercent)
        task.skipGeneration.set(
            extension.planFile.map { true }.orElse(false)
                .zip(providers.gradleProperty(SNAPSHOT_PROP_PLAN).map { it.isNotBlank() }.orElse(false)) { configured, override ->
                    configured || override
                }
                .zip(hasSingleShotOrScriptOverride) { hasPlan, hasOverride ->
                    hasPlan || hasOverride
                }
                .zip(extension.screens.map { list -> list.none { it.isNotBlank() } }.orElse(true)) { skip, noScreens ->
                    skip || noScreens
                }
        )
        task.planOutputFile.set(generatedPlanFile)
    }

    fun AbstractSnapshotCaptureTask.configureCommonSnapshotProperties() {
        snapshotEnabled.set(extension.enabled)
        outputDir.set(extension.outputDir)
        manifestFile.set(extension.manifestFile)
        configuredPlanFile.set(extension.planFile)
        generatedPlanFile.let { planProvider ->
            this.generatedPlanFile.set(planProvider)
        }
        screens.set(extension.screens)
        devices.set(extension.devices)
        themes.set(extension.themes)
        chrome.set(extension.chrome)
        settle.set(extension.settle)
        emitTrees.set(extension.emitTrees)
        emitA11yAudit.set(extension.emitA11yAudit)
        diffBaselineDir.set(extension.diffBaselineDir)
        diffOutDir.set(extension.diffOutDir)
        diffThresholdPercent.set(extension.diffThresholdPercent)
        extraArgs.set(extension.extraArgs)

        overrideScreen.set(providers.gradleProperty(SNAPSHOT_PROP_SCREEN))
        overrideDevice.set(providers.gradleProperty(SNAPSHOT_PROP_DEVICE))
        overrideTheme.set(providers.gradleProperty(SNAPSHOT_PROP_THEME))
        overridePlan.set(providers.gradleProperty(SNAPSHOT_PROP_PLAN))
        overrideOut.set(providers.gradleProperty(SNAPSHOT_PROP_OUT))
        overrideChrome.set(providers.gradleProperty(SNAPSHOT_PROP_CHROME))
        overrideTree.set(providers.gradleProperty(SNAPSHOT_PROP_TREE))
        overrideCrop.set(providers.gradleProperty(SNAPSHOT_PROP_CROP))
        overrideScript.set(providers.gradleProperty(SNAPSHOT_PROP_SCRIPT))
        overrideStrip.set(providers.gradleProperty(SNAPSHOT_PROP_STRIP))

        dependsOn(generatePlanTask)
    }

    val nativeCaptureTask = tasks.register(
        CAPTURE_NATIVE_SNAPSHOTS_TASK_NAME,
        ComposeCaptureNativeSnapshotsTask::class.java,
    ) { task ->
        task.group = SNAPSHOT_TASK_GROUP
        task.description = "Captures headless Compose snapshots using the native executable."
        task.configureCommonSnapshotProperties()
        task.autoPlanFile.set(nativeAutoPlanFile)
        task.executable.convention(extension.nativeExecutable)
    }

    val desktopCaptureTask = tasks.register(
        CAPTURE_DESKTOP_SNAPSHOTS_TASK_NAME,
        ComposeCaptureDesktopSnapshotsTask::class.java,
    ) { task ->
        task.group = SNAPSHOT_TASK_GROUP
        task.description = "Captures headless Compose snapshots using the configured desktop JVM runner."
        task.configureCommonSnapshotProperties()
        task.autoPlanFile.set(desktopAutoPlanFile)
        task.mainClass.set(extension.desktopMainClass)
    }

    val androidCaptureTask = tasks.register(
        CAPTURE_ANDROID_SNAPSHOTS_TASK_NAME,
        ComposeCaptureAndroidSnapshotsTask::class.java,
    ) { task ->
        task.group = SNAPSHOT_TASK_GROUP
        task.description = "Captures Compose snapshots via Android Robolectric host tests."
        task.configureCommonSnapshotProperties()
        task.androidTestFilter.set(extension.androidTestFilter)
    }

    val listScreensTask = tasks.register(
        LIST_SCREENS_TASK_NAME,
        ComposeListScreensTask::class.java,
    ) { task ->
        task.group = SNAPSHOT_TASK_GROUP
        task.description = "Lists registered snapshot screens (--list-scenes --json)."
        task.snapshotEnabled.set(extension.enabled)
        task.nativeExecutable.convention(extension.nativeExecutable)
        task.desktopMainClass.set(extension.desktopMainClass)
        task.preferDesktopRunner.convention(false)
    }

    val umbrellaEnabled = extension.enabled
    val umbrellaTask = tasks.register(
        CAPTURE_SCREENSHOTS_UMBRELLA_TASK_NAME,
        Task::class.java,
    ) { task ->
        task.group = SNAPSHOT_TASK_GROUP
        task.description = "Captures headless Compose snapshots across all configured platforms."
        task.onlyIf { umbrellaEnabled.getOrElse(true) }
    }

    val requestedTasks = gradle.startParameter.taskNames
    val hasSnapshotCliOverride = SNAPSHOT_OVERRIDE_PROPERTIES.any { prop ->
        !providers.gradleProperty(prop).orNull.isNullOrBlank()
    }
    val androidCaptureRequested = requestedTasks.any { taskName ->
        taskName == CAPTURE_ANDROID_SNAPSHOTS_TASK_NAME ||
            taskName.endsWith(":$CAPTURE_ANDROID_SNAPSHOTS_TASK_NAME") ||
            taskName == CAPTURE_SCREENSHOTS_UMBRELLA_TASK_NAME ||
            taskName.endsWith(":$CAPTURE_SCREENSHOTS_UMBRELLA_TASK_NAME")
    }
    val androidArgsActive = objects.property(Boolean::class.java).convention(
        extension.enabled.map { isEnabled ->
            isEnabled && (androidCaptureRequested || hasSnapshotCliOverride)
        }
    )

    onAfterEvaluateCompat {
        var hasNativePlatform = extension.nativeExecutable.isPresent
        val hasDesktopPlatform = extension.desktopMainClass.isPresent
        var matchedAndroidTestTaskName: String? = null

        // Auto-wire host KMP native executable (mingwX64 on Windows, linuxX64 on Linux)
        val mpp = extensions.findByType(KotlinMultiplatformExtension::class.java)
        if (mpp != null) {
            val hostFamily = when (currentOS) {
                OS.Windows -> Family.MINGW
                OS.Linux -> Family.LINUX
                else -> null
            }
            if (hostFamily != null) {
                val nativeBinding = findHostDebugExecutable(mpp, hostFamily)
                if (nativeBinding != null) {
                    val (nativeTarget, binary) = nativeBinding
                    val copyResourcesTaskName = copyComposeResourcesNativeTaskName(nativeTarget.targetName, binary.name)
                    val stageSkikoTaskName = stageSkikoNativeRuntimeTaskName(nativeTarget.targetName, binary.name)
                    val exeProvider = layout.file(binary.linkTaskProvider.flatMap { it.outputFile })

                    if (!extension.nativeExecutable.isPresent) {
                        hasNativePlatform = true
                        nativeCaptureTask.configure { task ->
                            task.executable.set(extension.nativeExecutable.orElse(exeProvider))
                            task.dependsOn(binary.linkTaskProvider)
                            task.dependsOn(tasks.matching { it.name == copyResourcesTaskName || it.name == stageSkikoTaskName })
                        }
                    }

                    if (!extension.nativeExecutable.isPresent && !extension.desktopMainClass.isPresent) {
                        listScreensTask.configure { task ->
                            task.nativeExecutable.set(extension.nativeExecutable.orElse(exeProvider))
                            task.dependsOn(binary.linkTaskProvider)
                            task.dependsOn(tasks.matching { it.name == copyResourcesTaskName || it.name == stageSkikoTaskName })
                        }
                    }
                }
            }

            // Wire KMP JVM target classpath for desktop runner
            val jvmTarget = mpp.targets.withType(KotlinJvmTarget::class.java).firstOrNull()
            if (jvmTarget != null) {
                val mainCompilation = jvmTarget.compilations.findByName("main")
                if (mainCompilation != null) {
                    desktopCaptureTask.configure { task ->
                        task.runtimeClasspath.from(mainCompilation.runtimeDependencyFiles, mainCompilation.output.allOutputs)
                        task.dependsOn(mainCompilation.compileTaskProvider)
                        tasks.findByName(mainCompilation.processResourcesTaskName)?.let { task.dependsOn(it) }
                    }
                    listScreensTask.configure { task ->
                        task.desktopRuntimeClasspath.from(mainCompilation.runtimeDependencyFiles, mainCompilation.output.allOutputs)
                        if (extension.desktopMainClass.isPresent && !extension.nativeExecutable.isPresent) {
                            task.preferDesktopRunner.set(true)
                            task.dependsOn(mainCompilation.compileTaskProvider)
                            tasks.findByName(mainCompilation.processResourcesTaskName)?.let { task.dependsOn(it) }
                        }
                    }
                }
            }
        } else if (plugins.hasPlugin(KOTLIN_JVM_PLUGIN_ID)) {
            val mainSourceSet = javaSourceSets.findByName("main")
            if (mainSourceSet != null) {
                desktopCaptureTask.configure { task ->
                    task.runtimeClasspath.from(mainSourceSet.runtimeClasspath)
                    tasks.findByName(mainSourceSet.classesTaskName)?.let { task.dependsOn(it) }
                }
                listScreensTask.configure { task ->
                    task.desktopRuntimeClasspath.from(mainSourceSet.runtimeClasspath)
                    if (extension.desktopMainClass.isPresent && !extension.nativeExecutable.isPresent) {
                        task.preferDesktopRunner.set(true)
                        tasks.findByName(mainSourceSet.classesTaskName)?.let { task.dependsOn(it) }
                    }
                }
            }
        }

        // Wire Android Robolectric host test task (prefer KMP testAndroidHostTest over testDebugUnitTest)
        val androidTestTaskProvider = when {
            "testAndroidHostTest" in tasks.names -> tasks.named("testAndroidHostTest", Test::class.java)
            "testDebugUnitTest" in tasks.names -> tasks.named("testDebugUnitTest", Test::class.java)
            else -> null
        }

        if (androidTestTaskProvider != null) {
            matchedAndroidTestTaskName = androidTestTaskProvider.name
            val jvmArgsProvider = SnapshotAndroidJvmArgsProvider(
                active = androidArgsActive,
                outputDir = extension.outputDir,
                manifestFile = extension.manifestFile,
                configuredPlanFile = extension.planFile,
                generatedPlanFile = generatedPlanFile,
                screens = extension.screens,
                devices = extension.devices,
                themes = extension.themes,
                chrome = extension.chrome,
                settle = extension.settle,
                emitTrees = extension.emitTrees,
                emitA11yAudit = extension.emitA11yAudit,
                diffBaselineDir = extension.diffBaselineDir,
                diffOutDir = extension.diffOutDir,
                diffThresholdPercent = extension.diffThresholdPercent,
                overrideScreen = providers.gradleProperty(SNAPSHOT_PROP_SCREEN),
                overrideDevice = providers.gradleProperty(SNAPSHOT_PROP_DEVICE),
                overrideTheme = providers.gradleProperty(SNAPSHOT_PROP_THEME),
                overridePlan = providers.gradleProperty(SNAPSHOT_PROP_PLAN),
                overrideOut = providers.gradleProperty(SNAPSHOT_PROP_OUT),
                overrideChrome = providers.gradleProperty(SNAPSHOT_PROP_CHROME),
                overrideTree = providers.gradleProperty(SNAPSHOT_PROP_TREE),
                overrideCrop = providers.gradleProperty(SNAPSHOT_PROP_CROP),
                overrideScript = providers.gradleProperty(SNAPSHOT_PROP_SCRIPT),
                overrideStrip = providers.gradleProperty(SNAPSHOT_PROP_STRIP),
            )
            androidTestTaskProvider.configure { testTask ->
                testTask.jvmArgumentProviders.add(jvmArgsProvider)
                testTask.mustRunAfter(generatePlanTask)
                if (androidCaptureRequested) {
                    val filterPattern = extension.androidTestFilter.orNull?.trim()?.takeIf { it.isNotEmpty() }
                    if (filterPattern != null) {
                        testTask.filter.includeTestsMatching(filterPattern)
                    }
                }
            }
            androidCaptureTask.configure { task ->
                task.androidTestTaskName.set(matchedAndroidTestTaskName)
                task.dependsOn(androidTestTaskProvider)
            }
        }

        umbrellaTask.configure { task ->
            if (hasNativePlatform) task.dependsOn(nativeCaptureTask)
            if (hasDesktopPlatform) task.dependsOn(desktopCaptureTask)
            if (matchedAndroidTestTaskName != null) task.dependsOn(androidCaptureTask)
        }
    }
}

private fun Project.onAfterEvaluateCompat(action: () -> Unit) {
    if (state.executed) {
        action()
    } else {
        afterEvaluate { action() }
    }
}

private fun findHostDebugExecutable(
    mpp: KotlinMultiplatformExtension,
    hostFamily: Family,
): Pair<KotlinNativeTarget, Executable>? {
    val candidates = mpp.targets.withType(KotlinNativeTarget::class.java)
        .filter { it.konanTarget.family == hostFamily }
    for (target in candidates) {
        val executables = target.binaries.withType(Executable::class.java)
        val debugBinary = executables.firstOrNull {
            it.buildType == NativeBuildType.DEBUG && it.name == "debugExecutable"
        } ?: executables.firstOrNull {
            it.buildType == NativeBuildType.DEBUG
        }
        if (debugBinary != null) {
            return target to debugBinary
        }
    }
    return null
}
