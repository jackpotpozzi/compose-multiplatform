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

import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Real Android implementation of [SnapshotEngine] powered by [AndroidSnapshotHost].
 *
 * Renders Compose screens through a genuine Android [androidx.compose.ui.platform.ComposeView],
 * real Android [android.content.res.Configuration], real [androidx.core.view.WindowInsetsCompat],
 * and native Android `Bitmap`/`Canvas` rasterization — working identically in Robolectric native
 * graphics host tests (`@GraphicsMode(NATIVE)`) and on physical Android devices.
 *
 * Reuses a single [AndroidSnapshotHost] (Activity + ComposeView + Recomposer) across all shots in
 * [runPlan] for fast multi-screen batch capture.
 */
class AndroidSnapshotEngine(
    private val activityProvider: (() -> android.app.Activity)? = null,
) : SnapshotEngine {

    override fun renderShot(
        catalog: SnapshotCatalog,
        shot: ResolvedShot,
    ): ShotCaptureOutput {
        val screen = requireScreen(catalog, shot.screenId)
        val variant = catalog.resolveVariant(screen, shot.variant)
        val events = loadScriptEvents(shot)
        val env = shot.toSnapshotEnv(virtualTimeSeconds = 0.0)
        val managed = acquireManagedActivity()
        var host: AndroidSnapshotHost? = null
        var globalSetupRan = false
        var screenSetupRan = false
        return try {
            val activeHost = AndroidSnapshotHost(
                activity = managed.activity,
                initialEnv = env,
                initialChrome = shot.chrome,
                managedActivity = managed,
                initialContent = {},
            ).also { host = it }
            catalog.globalSetup?.invoke(env)
            globalSetupRan = true
            screen.setup?.invoke(env)
            screenSetupRan = true
            variant?.setup?.invoke(env)
            activeHost.mount(
                newEnv = env,
                chrome = shot.chrome,
                resetClock = true,
                content = screen.content,
            )
            executeShotOnHost(
                host = activeHost,
                screen = screen,
                shot = shot,
                events = events,
                isReusedHost = false,
            ).output
        } finally {
            ignoreErrors { host?.close() }
            if (host == null) {
                ignoreErrors { managed.close() }
            }
            if (screenSetupRan) {
                ignoreErrors { screen.teardown?.invoke() }
            }
            if (globalSetupRan) {
                ignoreErrors { catalog.globalTeardown?.invoke() }
            }
        }
    }

    override fun runPlan(
        catalog: SnapshotCatalog,
        shots: List<ResolvedShot>,
        onProgress: ((ShotResult) -> Unit)?,
    ): List<ShotResult> {
        if (shots.isEmpty()) return emptyList()

        // Pre-validate every shot and eagerly parse referenced scripts before acquiring any Activity.
        val prepared = shots.map { shot ->
            val screen = requireScreen(catalog, shot.screenId)
            val variant = catalog.resolveVariant(screen, shot.variant)
            val events = loadScriptEvents(shot)
            PreparedAndroidShot(shot = shot, screen = screen, variant = variant, events = events)
        }

        val results = ArrayList<ShotResult>(prepared.size)
        val managed = acquireManagedActivity()
        var host: AndroidSnapshotHost? = null
        var lastMountKey: MountReuseKey? = null
        var activeScreen: SnapshotScreen? = null
        var globalSetupRan = false
        var screenSetupRan = false

        fun tearDownActive() {
            val prevScreen = activeScreen
            val hadScreenSetup = screenSetupRan
            val hadGlobalSetup = globalSetupRan
            activeScreen = null
            screenSetupRan = false
            globalSetupRan = false
            lastMountKey = null
            if (hadScreenSetup) {
                ignoreErrors { prevScreen?.teardown?.invoke() }
            }
            if (hadGlobalSetup) {
                ignoreErrors { catalog.globalTeardown?.invoke() }
            }
        }

        try {
            for (item in prepared) {
                val shot = item.shot
                val screen = item.screen
                val variant = item.variant
                val startNs = SnapshotIo.monotonicTimeNanos()
                val initialEnv = shot.toSnapshotEnv(virtualTimeSeconds = 0.0)

                val mountKey = MountReuseKey(
                    screenId = screen.fullPath,
                    variant = variant?.name,
                    effectiveDevice = shot.effectiveDevice,
                    theme = shot.theme,
                    layoutDirection = shot.layoutDirection,
                    fontScale = shot.fontScale,
                    locale = shot.locale,
                    preferences = shot.preferences,
                    keyboardInsetDp = shot.keyboardInsetDp,
                    chrome = shot.chrome,
                    fps = shot.fps,
                    extraParams = shot.extraParams,
                )

                val isStatefulShot = item.events.isNotEmpty() ||
                    shot.frames != null ||
                    shot.treeAtSeconds.isNotEmpty() ||
                    shot.treeAtSpecs.isNotEmpty() ||
                    shot.atSpec != null ||
                    shot.startSpec != null
                val canForwardStep = host != null &&
                    lastMountKey == mountKey &&
                    !isStatefulShot &&
                    shot.atSeconds >= host.virtualTimeSeconds

                val activeHost = host ?: AndroidSnapshotHost(
                    activity = managed.activity,
                    initialEnv = initialEnv,
                    initialChrome = shot.chrome,
                    managedActivity = null,
                    initialContent = {},
                ).also { host = it }

                if (!canForwardStep) {
                    if (activeScreen != null || globalSetupRan || screenSetupRan) {
                        ignoreErrors {
                            activeHost.mount(
                                newEnv = initialEnv,
                                chrome = shot.chrome,
                                resetClock = true,
                                content = {},
                            )
                        }
                        tearDownActive()
                    }
                    activeScreen = screen
                    catalog.globalSetup?.invoke(initialEnv)
                    globalSetupRan = true
                    screen.setup?.invoke(initialEnv)
                    screenSetupRan = true
                    variant?.setup?.invoke(initialEnv)
                    activeHost.mount(
                        newEnv = initialEnv,
                        chrome = shot.chrome,
                        resetClock = true,
                        content = screen.content,
                    )
                } else {
                    activeHost.chrome = shot.chrome
                }

                val (output, warnings) = executeShotOnHost(
                    host = activeHost,
                    screen = screen,
                    shot = shot,
                    events = item.events,
                    isReusedHost = canForwardStep,
                )
                lastMountKey = if (!isStatefulShot) mountKey else null

                val diffResult = writeShotOutputs(shot, output, warnings)
                val wallMs = (SnapshotIo.monotonicTimeNanos() - startNs) / 1_000_000.0
                val result = ShotResult(
                    index = shot.index,
                    screenId = screen.fullPath,
                    variant = variant?.name,
                    deviceId = shot.effectiveDevice.id,
                    widthPx = output.image.width,
                    heightPx = output.image.height,
                    scale = shot.scale,
                    outPath = shot.outPath,
                    treePath = shot.treePath,
                    auditPath = shot.a11yAuditPath,
                    stripPath = shot.stripPath,
                    virtualTimeSeconds = activeHost.virtualTimeSeconds,
                    wallMs = wallMs,
                    warnings = warnings,
                    diffResult = diffResult,
                )
                results.add(result)
                onProgress?.invoke(result)
            }
        } finally {
            ignoreErrors { host?.close() }
            host = null
            ignoreErrors { managed.close() }
            tearDownActive()
        }
        return results
    }

    override fun runScript(
        catalog: SnapshotCatalog,
        args: SnapshotArgs,
    ): List<ShotResult> {
        val scriptPath = args.scriptPath
            ?: throw IllegalArgumentException("runScript requires --script FILE.json")
        val scriptText = SnapshotIo.readTextFile(scriptPath)
        val parsedEvents = SnapshotScriptParser.parse(scriptText)
        val baseShot = ResolvedShot.fromSingleArgs(args, catalog).copy(
            scriptPath = scriptPath,
            scriptEvents = parsedEvents,
        )
        return runPlan(catalog, listOf(baseShot))
    }

    private fun executeShotOnHost(
        host: AndroidSnapshotHost,
        screen: SnapshotScreen,
        shot: ResolvedShot,
        events: List<ScriptEvent>,
        isReusedHost: Boolean,
    ): ExecutedShot {
        val dispatcher = AndroidScriptDispatcher(host)
        val adapter = object : TimelineHostAdapter {
            override val virtualTimeSeconds: Double
                get() = host.virtualTimeSeconds

            override fun stepTo(targetSeconds: Double, fps: Double) {
                host.advanceTo(targetSeconds, fps)
            }

            override fun performSingleFrame() {
                host.drainAndLayout()
            }

            override fun dispatchScriptEvent(event: ScriptEvent, fps: Double) {
                dispatcher.dispatchOne(event, fps)
            }

            override fun settle(maxPasses: Int, fps: Double, settleReady: (() -> Boolean)?): Boolean =
                host.settle(
                    fps = fps,
                    maxDurationSeconds = shot.maxSettleDurationSeconds,
                    settleReady = settleReady,
                )

            override fun captureFrame(applyChrome: Boolean): Pair<RgbaImage, List<String>> =
                host.captureFrame(applyChrome = applyChrome)

            override fun captureSemantics(): SemanticsTreeSnapshot =
                host.captureSemantics()
        }

        val rawOutput = runUnifiedShotTimeline(
            host = adapter,
            screen = screen,
            shot = shot,
            events = events,
            maxSettlePasses = max(10, (shot.maxSettleDurationSeconds * shot.fps).roundToInt()),
            isReusedHost = isReusedHost,
            captureStripFrames = shot.outDir != null || shot.stripPath != null,
            cropFrame = { img, tree, cropWarnings ->
                applyCrops(img, shot.crops, host, preCapturedTree = tree, warnings = cropWarnings)
            },
        )
        val combinedWarnings = ArrayList<String>(rawOutput.warnings.size + dispatcher.warnings.size)
        combinedWarnings.addAll(rawOutput.warnings)
        combinedWarnings.addAll(dispatcher.warnings)
        val output = if (dispatcher.warnings.isEmpty()) {
            rawOutput
        } else {
            rawOutput.copy(warnings = combinedWarnings.toList())
        }
        return ExecutedShot(output = output, warnings = combinedWarnings)
    }

    private fun loadScriptEvents(shot: ResolvedShot): List<ScriptEvent> {
        if (shot.scriptEvents.isNotEmpty()) return shot.scriptEvents
        val path = shot.scriptPath ?: return emptyList()
        return SnapshotScriptParser.parse(SnapshotIo.readTextFile(path))
    }

    private fun writeShotOutputs(
        shot: ResolvedShot,
        output: ShotCaptureOutput,
        warnings: MutableList<String>,
    ): DiffResult? {
        if (shot.outDir != null && output.stripFrames.isNotEmpty()) {
            SnapshotIo.mkdirs(shot.outDir)
            for ((idx, frame) in output.stripFrames.withIndex()) {
                val name = "frame_${idx.toString().padStart(4, '0')}.png"
                val framePath = File(shot.outDir, name).path
                SnapshotIo.writeBytesFile(framePath, SnapshotIo.encodePng(frame))
            }
        }

        if (shot.stripPath != null) {
            val tiles = if (output.stripFrames.isNotEmpty()) output.stripFrames else listOf(output.image)
            val strip = composeStrip(tiles, cols = shot.cols)
            SnapshotIo.writeBytesFile(shot.stripPath, SnapshotIo.encodePng(strip))
        }

        if (shot.outPath != null) {
            SnapshotIo.writeBytesFile(shot.outPath, SnapshotIo.encodePng(output.image))
        }

        if (shot.treePath != null) {
            val json = if (output.treeSnapshots.isNotEmpty()) {
                jsonObject {
                    put("screenId", shot.screenId)
                    put("variant", shot.variant)
                    put("primary", output.tree.toJson())
                    putArray("samples") {
                        for ((ts, tree) in output.treeSnapshots) {
                            addObject {
                                put("atSeconds", round3(ts))
                                put("tree", tree.toJson())
                            }
                        }
                    }
                }
            } else {
                output.tree.toJson()
            }
            SnapshotIo.writeTextFile(shot.treePath, json.toJsonString(pretty = true))
        }

        if (shot.a11yAuditPath != null) {
            val report = output.audit ?: auditAccessibility(output.tree)
            SnapshotIo.writeTextFile(shot.a11yAuditPath, report.toJson().toJsonString(pretty = true))
        }

        val baselineSpec = shot.diffBaselinePath ?: return null
        val baselineFile = resolveBaselineFile(baselineSpec, shot.outPath)
        if (!baselineFile.exists()) {
            warnings.add("diff baseline not found: ${baselineFile.path}")
            return null
        }
        val baselineImg = SnapshotIo.decodePng(SnapshotIo.readBytesFile(baselineFile.path))
        val diff = diffImages(
            baseline = baselineImg,
            actual = output.image,
            thresholdPercent = shot.diffThresholdPercent,
            generateDiffImage = shot.diffOutPath != null,
        )
        if (shot.diffOutPath != null && diff.diffImage != null) {
            val diffFile = resolveDiffOutputFile(shot.diffOutPath, shot.outPath)
            SnapshotIo.writeBytesFile(diffFile.path, SnapshotIo.encodePng(diff.diffImage))
        }
        return diff
    }

    private fun acquireManagedActivity(): ManagedSnapshotActivity {
        val explicit = activityProvider
        if (explicit != null) {
            return ManagedSnapshotActivity(activity = explicit(), ownsActivity = false)
        }
        return AndroidSnapshotActivityProvider.acquireActivity()
    }

    private fun requireScreen(catalog: SnapshotCatalog, screenId: String): SnapshotScreen {
        return catalog.findScreen(screenId)
            ?: throw IllegalArgumentException(
                "Unknown screen '$screenId'. Available: ${catalog.screens.joinToString { it.fullPath }}"
            )
    }
}

internal inline fun ignoreErrors(block: () -> Unit) {
    try {
        block()
    } catch (_: Exception) {
        // Best-effort cleanup.
    }
}

private data class PreparedAndroidShot(
    val shot: ResolvedShot,
    val screen: SnapshotScreen,
    val variant: SnapshotVariant?,
    val events: List<ScriptEvent>,
)

private data class ExecutedShot(
    val output: ShotCaptureOutput,
    val warnings: MutableList<String>,
)

private data class MountReuseKey(
    val screenId: String,
    val variant: String?,
    val effectiveDevice: DeviceProfile,
    val theme: SnapshotTheme,
    val layoutDirection: androidx.compose.ui.unit.LayoutDirection,
    val fontScale: Float,
    val locale: String?,
    val preferences: AccessibilityPreferences,
    val keyboardInsetDp: Float,
    val chrome: Boolean,
    val fps: Double,
    val extraParams: Map<String, String>,
)

private fun applyCrops(
    image: RgbaImage,
    crops: List<CropSpec>,
    host: AndroidSnapshotHost,
    preCapturedTree: SemanticsTreeSnapshot? = null,
    warnings: MutableList<String>? = null,
): RgbaImage {
    if (crops.isEmpty()) return image
    val scale = host.env.device.scale
    val tree by lazy { preCapturedTree ?: host.captureSemantics() }
    val rects = ArrayList<PixelRect>(crops.size)
    for (spec in crops) {
        val rect = when (spec) {
            is CropSpec.ByRectDp -> PixelRect.fromDpRoundedOut(
                xDp = spec.x,
                yDp = spec.y,
                widthDp = spec.width,
                heightDp = spec.height,
                scale = scale,
                maxW = image.width,
                maxH = image.height,
            )
            is CropSpec.ByKey -> {
                val node = resolveNodeByKey(tree, spec.key)
                val b = node?.boundsDp
                if (b != null && b.size >= 4) {
                    PixelRect.fromDpRoundedOut(
                        xDp = b[0].toFloat(),
                        yDp = b[1].toFloat(),
                        widthDp = b[2].toFloat(),
                        heightDp = b[3].toFloat(),
                        scale = tree.scale,
                        maxW = image.width,
                        maxH = image.height,
                    )
                } else {
                    null
                }
            }
        }
        if (rect != null) {
            rects.add(rect)
        } else {
            warnings?.add("crop target not found or empty: $spec")
        }
    }
    return when (rects.size) {
        0 -> image
        1 -> cropRgba(image, rects[0])
        else -> composeFrameTile(image, rects)
    }
}

private fun resolveBaselineFile(baselineSpec: String, outPath: String?): File {
    val file = File(baselineSpec)
    if (file.isDirectory) {
        val name = outPath?.let { File(it).name } ?: "shot.png"
        return File(file, name)
    }
    return file
}

private fun resolveDiffOutputFile(diffOutSpec: String, outPath: String?): File {
    val file = File(diffOutSpec)
    if (file.isDirectory || !diffOutSpec.lowercase().endsWith(".png")) {
        val baseName = outPath?.let { File(it).nameWithoutExtension } ?: "shot"
        return File(file, "$baseName.diff.png")
    }
    return file
}
