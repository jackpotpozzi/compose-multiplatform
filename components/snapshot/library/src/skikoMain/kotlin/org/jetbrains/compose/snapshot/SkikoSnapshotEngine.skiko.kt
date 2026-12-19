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

import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.ceil

/**
 * Headless Skiko rendering backend implementing [SnapshotEngine] across Desktop JVM, Windows
 * Native, Linux Native, Apple Native, and Web targets without requiring an OS window or display.
 */
class SkikoSnapshotEngine : SnapshotEngine {
    override fun renderShot(catalog: SnapshotCatalog, shot: ResolvedShot): ShotCaptureOutput {
        val screen = catalog.findScreen(shot.screenId)
            ?: throw IllegalArgumentException(
                "Unknown screen '${shot.screenId}'. Available: ${catalog.screens.joinToString { it.fullPath }}"
            )
        val variant = catalog.resolveVariant(screen, shot.variant)
        val events = loadScriptEvents(shot)
        val initialEnv = shot.toSnapshotEnv(0.0)

        var host: HeadlessComposeHost? = null
        var globalSetupRan = false
        var screenSetupRan = false
        HeadlessMainDispatcher.ensureInstalled()
        try {
            catalog.globalSetup?.invoke(initialEnv)
            globalSetupRan = true
            screen.setup?.invoke(initialEnv)
            screenSetupRan = true
            variant?.setup?.invoke(initialEnv)
            host = HeadlessComposeHost(initialEnv, screen.content)
            return executeShotOnHost(host, screen, shot, events, isReusedHost = false)
        } finally {
            host?.close()
            if (screenSetupRan) {
                runQuietly { screen.teardown?.invoke() }
            }
            if (globalSetupRan) {
                runQuietly { catalog.globalTeardown?.invoke() }
            }
        }
    }

    override fun runPlan(
        catalog: SnapshotCatalog,
        shots: List<ResolvedShot>,
        onProgress: ((ShotResult) -> Unit)?,
    ): List<ShotResult> {
        if (shots.isEmpty()) return emptyList()
        HeadlessMainDispatcher.ensureInstalled()

        // Validate every shot and eagerly parse referenced scripts before opening any Skia surface.
        val prepared = shots.map { shot ->
            val screen = catalog.findScreen(shot.screenId)
                ?: throw IllegalArgumentException(
                    "Shot #${shot.index}: unknown screen '${shot.screenId}'. Available: ${catalog.screens.joinToString { it.fullPath }}"
                )
            val variant = catalog.resolveVariant(screen, shot.variant)
            val events = loadScriptEvents(shot)
            PreparedShot(shot, screen, variant, events)
        }

        val results = ArrayList<ShotResult>(prepared.size)
        var activeHost: HeadlessComposeHost? = null
        var activeReuseKey: HostReuseKey? = null
        var activeScreen: SnapshotScreen? = null
        var activeGlobalSetupRan = false
        var activeScreenSetupRan = false
        var activeVirtualTime = 0.0
        var activeCanReuse = false

        fun tearDownActive() {
            activeHost?.close()
            activeHost = null
            val prevScreen = activeScreen
            val tearScreen = activeScreenSetupRan
            val tearGlobal = activeGlobalSetupRan
            activeScreen = null
            activeScreenSetupRan = false
            activeGlobalSetupRan = false
            activeReuseKey = null
            activeCanReuse = false
            activeVirtualTime = 0.0
            if (tearScreen && prevScreen != null) {
                runQuietly { prevScreen.teardown?.invoke() }
            }
            if (tearGlobal) {
                runQuietly { catalog.globalTeardown?.invoke() }
            }
        }

        try {
            for (item in prepared) {
                val shot = item.shot
                val wallStart = SnapshotIo.monotonicTimeNanos()
                val reuseKey = HostReuseKey.from(shot)
                val isStatefulShot = item.events.isNotEmpty() ||
                    shot.frames != null ||
                    shot.treeAtSeconds.isNotEmpty() ||
                    shot.treeAtSpecs.isNotEmpty() ||
                    shot.atSpec != null ||
                    shot.startSpec != null
                val canReuse = activeCanReuse &&
                    activeHost != null &&
                    activeReuseKey == reuseKey &&
                    !isStatefulShot &&
                    shot.atSeconds >= activeVirtualTime

                val host = if (canReuse) {
                    activeHost!!
                } else {
                    tearDownActive()
                    val initialEnv = shot.toSnapshotEnv(0.0)
                    activeScreen = item.screen
                    catalog.globalSetup?.invoke(initialEnv)
                    activeGlobalSetupRan = true
                    item.screen.setup?.invoke(initialEnv)
                    activeScreenSetupRan = true
                    item.variant?.setup?.invoke(initialEnv)
                    HeadlessComposeHost(initialEnv, item.screen.content).also {
                        activeHost = it
                        activeReuseKey = reuseKey
                    }
                }

                val capture = executeShotOnHost(
                    host = host,
                    screen = item.screen,
                    shot = shot,
                    events = item.events,
                    isReusedHost = canReuse,
                )
                activeVirtualTime = host.virtualTimeSeconds
                activeCanReuse = !isStatefulShot

                val writtenWarnings = ArrayList(capture.warnings)
                val diffResult = writeShotArtifacts(shot, capture, writtenWarnings)
                val wallMs = (SnapshotIo.monotonicTimeNanos() - wallStart).toDouble() / 1_000_000.0

                val result = ShotResult(
                    index = shot.index,
                    screenId = shot.screenId,
                    variant = shot.variant,
                    deviceId = shot.effectiveDevice.id,
                    widthPx = capture.image.width,
                    heightPx = capture.image.height,
                    scale = shot.scale,
                    outPath = shot.outPath,
                    treePath = shot.treePath,
                    auditPath = shot.a11yAuditPath,
                    stripPath = shot.stripPath,
                    virtualTimeSeconds = host.virtualTimeSeconds,
                    wallMs = wallMs,
                    warnings = writtenWarnings,
                    diffResult = diffResult,
                )
                results.add(result)
                onProgress?.invoke(result)
            }
        } finally {
            tearDownActive()
        }
        return results
    }

    override fun runScript(catalog: SnapshotCatalog, args: SnapshotArgs): List<ShotResult> {
        val scriptPath = args.scriptPath
            ?: throw IllegalArgumentException("--script path is required for runScript")
        val jsonText = SnapshotIo.readTextFile(scriptPath)
        val events = SnapshotScriptParser.parse(jsonText)
        val shot = ResolvedShot.fromSingleArgs(args, catalog).copy(scriptEvents = events)
        return runPlan(catalog, listOf(shot))
    }

    private fun executeShotOnHost(
        host: HeadlessComposeHost,
        screen: SnapshotScreen,
        shot: ResolvedShot,
        events: List<ScriptEvent>,
        isReusedHost: Boolean,
    ): ShotCaptureOutput {
        val maxSettlePasses = maxSettlePassesFor(shot)

        if (!isReusedHost) {
            host.warmup(passes = 2)
        }

        val dispatcher = SkikoScriptDispatcher(host, applyChrome = shot.chrome)
        val adapter = object : TimelineHostAdapter {
            override val virtualTimeSeconds: Double
                get() = host.virtualTimeSeconds

            override fun stepTo(targetSeconds: Double, fps: Double) {
                host.stepTo(targetSeconds, fps)
            }

            override fun performSingleFrame() {
                host.performSingleFrame(host.virtualTimeNanos)
            }

            override fun dispatchScriptEvent(event: ScriptEvent, fps: Double) {
                dispatcher.dispatchEvent(event, fps)
            }

            override fun settle(maxPasses: Int, fps: Double, settleReady: (() -> Boolean)?): Boolean =
                host.settle(maxPasses = maxPasses, fps = fps, settleReady = settleReady)

            override fun captureFrame(applyChrome: Boolean): Pair<RgbaImage, List<String>> =
                host.captureRgba(applyChrome = applyChrome)

            override fun captureSemantics(): SemanticsTreeSnapshot =
                host.captureSemanticsTree()
        }

        val output = runUnifiedShotTimeline(
            host = adapter,
            screen = screen,
            shot = shot,
            events = events,
            maxSettlePasses = maxSettlePasses,
            isReusedHost = isReusedHost,
            captureStripFrames = shot.outDir != null || shot.stripPath != null,
            cropFrame = { img, tree, warnings ->
                val rects = resolveCropRects(tree, shot.crops, img.width, img.height, warnings)
                when (rects.size) {
                    0 -> img
                    1 -> cropRgba(img, rects[0])
                    else -> composeFrameTile(img, rects)
                }
            },
        )
        val scriptWarnings = dispatcher.consumeWarnings()
        return if (scriptWarnings.isEmpty()) {
            output
        } else {
            output.copy(warnings = output.warnings + scriptWarnings)
        }
    }

    private fun writeShotArtifacts(
        shot: ResolvedShot,
        capture: ShotCaptureOutput,
        warnings: MutableList<String>,
    ): DiffResult? {
        // 1. Write sequence frames to outDir if requested.
        if (shot.outDir != null && capture.stripFrames.isNotEmpty()) {
            SnapshotIo.mkdirs(shot.outDir)
            val baseDir = shot.outDir.trimEnd('/', '\\')
            capture.stripFrames.forEachIndexed { idx, frame ->
                val padded = idx.toString().padStart(4, '0')
                val framePath = "$baseDir/frame_$padded.png"
                SnapshotIo.writeBytesFile(framePath, SnapshotIo.encodePng(frame))
            }
        }

        // 2. Write filmstrip contact sheet if requested.
        if (shot.stripPath != null) {
            val tiles = if (capture.stripFrames.isNotEmpty()) capture.stripFrames else listOf(capture.image)
            val stripImage = composeStrip(tiles, cols = shot.cols)
            SnapshotIo.writeBytesFile(shot.stripPath, SnapshotIo.encodePng(stripImage))
        }

        // 3. Write single shot PNG (already cropped if shot.crops was non-empty).
        if (shot.outPath != null) {
            SnapshotIo.writeBytesFile(shot.outPath, SnapshotIo.encodePng(capture.image))
        }

        // 4. Write semantics tree JSON (single or multi-timestamp samples).
        if (shot.treePath != null) {
            val json = if (capture.treeSnapshots.isEmpty()) {
                capture.tree.toJson()
            } else {
                jsonObject {
                    put("screenId", shot.screenId)
                    put("variant", shot.variant)
                    put("primary", capture.tree.toJson())
                    putArray("samples") {
                        for ((ts, tree) in capture.treeSnapshots) {
                            addObject {
                                put("atSeconds", round3(ts))
                                put("tree", tree.toJson())
                            }
                        }
                    }
                }
            }
            SnapshotIo.writeTextFile(shot.treePath, json.toJsonString(pretty = true))
        }

        // 5. Write accessibility audit JSON if requested.
        if (shot.a11yAuditPath != null && capture.audit != null) {
            SnapshotIo.writeTextFile(shot.a11yAuditPath, capture.audit.toJson().toJsonString(pretty = true))
        }

        // 6. Optional visual baseline diff.
        val baselineSpec = shot.diffBaselinePath ?: return null
        val resolvedBaseline = resolveDiffPath(baselineSpec, shot.outPath, shot.screenId)
        if (!SnapshotIo.fileExists(resolvedBaseline)) {
            warnings.add("diff baseline not found: $resolvedBaseline")
            return null
        }
        val baselineBytes = SnapshotIo.readBytesFile(resolvedBaseline)
        val baselineImage = SnapshotIo.decodePng(baselineBytes)
        val diff = diffImages(
            baseline = baselineImage,
            actual = capture.image,
            thresholdPercent = shot.diffThresholdPercent,
            generateDiffImage = shot.diffOutPath != null,
        )
        if (shot.diffOutPath != null && diff.diffImage != null) {
            val outDiffPath = resolveDiffPath(shot.diffOutPath, shot.outPath, shot.screenId)
            SnapshotIo.writeBytesFile(outDiffPath, SnapshotIo.encodePng(diff.diffImage))
        }
        return diff
    }

    private fun resolveDiffPath(spec: String, shotOutPath: String?, screenId: String): String {
        val trimmed = spec.trim()
        if (trimmed.endsWith(".png", ignoreCase = true)) return trimmed
        val fileName = shotOutPath
            ?.replace('\\', '/')
            ?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() }
            ?: "${screenId.replace('/', '_')}.png"
        return "${trimmed.trimEnd('/', '\\')}/$fileName"
    }

    private fun loadScriptEvents(shot: ResolvedShot): List<ScriptEvent> {
        if (shot.scriptEvents.isNotEmpty()) return shot.scriptEvents
        val path = shot.scriptPath ?: return emptyList()
        val text = SnapshotIo.readTextFile(path)
        return SnapshotScriptParser.parse(text)
    }

    private fun maxSettlePassesFor(shot: ResolvedShot): Int {
        val fromDuration = ceil(shot.maxSettleDurationSeconds * shot.fps).toInt()
        return fromDuration.coerceIn(10, 1200)
    }

    private inline fun runQuietly(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
        }
    }

    private data class PreparedShot(
        val shot: ResolvedShot,
        val screen: SnapshotScreen,
        val variant: SnapshotVariant?,
        val events: List<ScriptEvent>,
    )

    private data class HostReuseKey(
        val screenId: String,
        val variant: String?,
        val deviceId: String,
        val widthDp: Float,
        val heightDp: Float,
        val scale: Float,
        val theme: SnapshotTheme,
        val layoutDirection: LayoutDirection,
        val fontScale: Float,
        val locale: String?,
        val preferences: AccessibilityPreferences,
        val safeArea: SnapshotInsetsDp,
        val keyboardInsetDp: Float,
        val fps: Double,
        val extraParams: Map<String, String>,
    ) {
        companion object {
            fun from(shot: ResolvedShot): HostReuseKey = HostReuseKey(
                screenId = shot.screenId,
                variant = shot.variant,
                deviceId = shot.device.id,
                widthDp = shot.widthDp,
                heightDp = shot.heightDp,
                scale = shot.scale,
                theme = shot.theme,
                layoutDirection = shot.layoutDirection,
                fontScale = shot.fontScale,
                locale = shot.locale,
                preferences = shot.preferences,
                safeArea = shot.safeArea,
                keyboardInsetDp = shot.keyboardInsetDp,
                fps = shot.fps,
                extraParams = shot.extraParams,
            )
        }
    }
}

actual fun createDefaultSnapshotEngine(): SnapshotEngine = SkikoSnapshotEngine()
