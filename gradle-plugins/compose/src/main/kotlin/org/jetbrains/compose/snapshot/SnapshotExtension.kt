/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.snapshot

import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.ProjectLayout
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import javax.inject.Inject

internal const val SNAPSHOT_TASK_GROUP = "compose snapshots"
internal const val SNAPSHOT_DEFAULT_OUTPUT_DIR = "compose-snapshots"

/**
 * DSL extension configured via `compose.snapshots { ... }` for headless
 * multi-form-factor Compose Multiplatform snapshot capture and diffing.
 */
abstract class SnapshotExtension @Inject constructor(
    objects: ObjectFactory,
    layout: ProjectLayout,
) {
    /**
     * Enables or disables snapshot task execution for this project.
     * Defaults to `true`.
     */
    val enabled: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /**
     * Output directory for captured PNGs, semantic trees, a11y audits, and manifests.
     * Defaults to `build/compose-snapshots`.
     */
    val outputDir: DirectoryProperty = objects.directoryProperty().convention(
        layout.buildDirectory.dir(SNAPSHOT_DEFAULT_OUTPUT_DIR)
    )

    /**
     * Optional explicit `--plan` JSON file. When omitted, `composeGenerateSnapshotPlan`
     * synthesizes a plan from [screens] × [devices] × [themes].
     */
    val planFile: RegularFileProperty = objects.fileProperty()

    /**
     * Output manifest JSON path summarizing captured shots.
     * Defaults to `<outputDir>/manifest.json`.
     */
    val manifestFile: RegularFileProperty = objects.fileProperty().convention(
        outputDir.file("manifest.json")
    )

    /**
     * Device preset IDs (or `WxH` / `WxH@scale` specs) to capture.
     * Defaults to `listOf("desktop", "android-phone")`.
     */
    val devices: ListProperty<String> = objects.listProperty(String::class.java)
        .convention(listOf("desktop", "android-phone"))

    /**
     * Themes to capture (e.g. `"dark"`, `"light"`).
     * Defaults to `listOf("dark")`.
     */
    val themes: ListProperty<String> = objects.listProperty(String::class.java)
        .convention(listOf("dark"))

    /**
     * Screen IDs to capture. Empty means all screens registered in the snapshot catalog.
     */
    val screens: ListProperty<String> = objects.listProperty(String::class.java)
        .convention(emptyList())

    /**
     * Whether to render device chrome (status bar, navigation bar, window frame) around captures.
     * Defaults to `false`.
     */
    val chrome: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /**
     * Whether to settle animations and pending layout frames before capturing.
     * Defaults to `true`.
     */
    val settle: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /**
     * Whether to emit semantic/layout tree JSON dumps alongside captured PNGs.
     * Defaults to `false`.
     */
    val emitTrees: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /**
     * Whether to emit accessibility audit JSON reports alongside captured PNGs.
     * Defaults to `false`.
     */
    val emitA11yAudit: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /**
     * Optional directory containing baseline PNGs for visual regression diffing.
     */
    val diffBaselineDir: DirectoryProperty = objects.directoryProperty()

    /**
     * Optional directory where highlighted diff PNGs and reports are written.
     */
    val diffOutDir: DirectoryProperty = objects.directoryProperty()

    /**
     * Maximum allowed diff percentage (0.0–100.0) before a diff fails verification.
     * Defaults to `0.0`.
     */
    val diffThresholdPercent: Property<Double> = objects.property(Double::class.java).convention(0.0)

    /**
     * Optional JVM main class for `composeCaptureDesktopScreenshots`.
     */
    val desktopMainClass: Property<String> = objects.property(String::class.java)

    /**
     * Optional native executable path for `composeCaptureNativeSnapshots`.
     * When unset, auto-wires from a KMP `mingwX64` or `linuxX64` `debugExecutable` binary if present.
     */
    val nativeExecutable: RegularFileProperty = objects.fileProperty()

    /**
     * Optional Android Robolectric host test class filter for `composeCaptureAndroidScreenshots`.
     */
    val androidTestFilter: Property<String> = objects.property(String::class.java)

    /**
     * Extra CLI arguments appended to native and desktop capture invocations.
     */
    val extraArgs: ListProperty<String> = objects.listProperty(String::class.java)
        .convention(emptyList())

    /**
     * Replaces [devices] with the given preset IDs or size specs.
     */
    fun devices(vararg names: String) {
        devices.set(names.toList())
    }

    /**
     * Replaces [themes] with the given theme names.
     */
    fun themes(vararg names: String) {
        themes.set(names.toList())
    }

    /**
     * Replaces [screens] with the given screen IDs.
     */
    fun screens(vararg names: String) {
        screens.set(names.toList())
    }
}
