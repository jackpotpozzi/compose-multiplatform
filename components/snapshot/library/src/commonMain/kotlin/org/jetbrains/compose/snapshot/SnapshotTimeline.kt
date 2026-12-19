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

import kotlin.math.abs

/**
 * Timestamp specification for `--at`, `--start`, and `--tree-at`, supporting either a numeric
 * virtual timestamp in seconds or a symbolic script mark with an optional offset
 * (`"opened"`, `"opened+0.12"`, `"opened-0.05"`).
 */
sealed class SnapshotTimeSpec {
    /** Explicit non-negative virtual timestamp in seconds. */
    data class Seconds(val value: Double) : SnapshotTimeSpec()

    /** Symbolic script mark name with an optional signed offset in seconds. */
    data class MarkOffset(
        val markName: String,
        val offsetSeconds: Double = 0.0,
    ) : SnapshotTimeSpec()

    companion object {
        const val MAX_SECONDS: Double = SnapshotArgs.MAX_SECONDS

        /** Returns true if [name] is a valid symbolic mark identifier (`[A-Za-z_][A-Za-z0-9_.]*`). */
        fun isValidMarkName(name: String): Boolean {
            if (name.isEmpty()) return false
            val first = name[0]
            if (!(first in 'A'..'Z' || first in 'a'..'z' || first == '_')) return false
            for (i in 1 until name.length) {
                val c = name[i]
                val ok = (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || c == '_' || c == '.'
                if (!ok) return false
            }
            return true
        }

        /**
         * Parses a timestamp string as either a finite number in `[0, MAX_SECONDS]` (with optional
         * trailing `s`) or `MARK`, `MARK+SECONDS`, or `MARK-SECONDS`.
         *
         * @throws IllegalArgumentException on invalid syntax or out-of-range values.
         */
        fun parse(raw: String, label: String): SnapshotTimeSpec {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                throw IllegalArgumentException("$label must not be empty")
            }

            // Try plain numeric timestamp first (optional trailing 's', e.g. "0.25" or "0.25s").
            val numericCandidate = if (trimmed.endsWith('s') || trimmed.endsWith('S')) {
                val prefix = trimmed.dropLast(1)
                if (prefix.isNotEmpty() && !prefix.last().isWhitespace() &&
                    (prefix[0] in '0'..'9' || prefix[0] == '.' || prefix[0] == '+' || prefix[0] == '-')
                ) {
                    prefix
                } else {
                    null
                }
            } else if (trimmed[0] in '0'..'9' || trimmed[0] == '.' || trimmed[0] == '+' || trimmed[0] == '-') {
                trimmed
            } else {
                null
            }

            if (numericCandidate != null) {
                if (numericCandidate[0] == '-' || !isStrictDecimalNumber(numericCandidate)) {
                    throw IllegalArgumentException(
                        "$label: invalid timestamp '$raw'; expected non-negative decimal seconds in [0, $MAX_SECONDS] or MARK[+/-SECONDS]"
                    )
                }
                val secs = numericCandidate.toDoubleOrNull()
                    ?: throw IllegalArgumentException(
                        "$label: invalid timestamp '$raw'; expected seconds in [0, $MAX_SECONDS] or MARK[+/-SECONDS]"
                    )
                if (!secs.isFinite() || secs < 0.0 || secs > MAX_SECONDS) {
                    throw IllegalArgumentException(
                        "$label: timestamp must be a finite number in [0, $MAX_SECONDS], got '$raw'"
                    )
                }
                return Seconds(if (secs == 0.0) 0.0 else secs)
            }

            // Parse MARK, MARK+OFFSET, or MARK-OFFSET.
            val plusIdx = trimmed.indexOf('+')
            val minusIdx = trimmed.indexOf('-')
            val opIdx = when {
                plusIdx >= 0 && minusIdx >= 0 -> minOf(plusIdx, minusIdx)
                plusIdx >= 0 -> plusIdx
                minusIdx >= 0 -> minusIdx
                else -> -1
            }

            if (opIdx < 0) {
                if (!isValidMarkName(trimmed)) {
                    throw IllegalArgumentException(
                        "$label: invalid mark time '$raw'; expected seconds, a mark name, or MARK+SECONDS/MARK-SECONDS"
                    )
                }
                return MarkOffset(trimmed, 0.0)
            }

            val name = trimmed.substring(0, opIdx).trim()
            val sign = if (trimmed[opIdx] == '-') -1.0 else 1.0
            val rawOffsetToken = trimmed.substring(opIdx + 1).trim()
            val rawOffset = if (rawOffsetToken.endsWith('s') || rawOffsetToken.endsWith('S')) {
                val prefix = rawOffsetToken.dropLast(1)
                if (prefix.isEmpty() || prefix.last().isWhitespace()) "" else prefix
            } else {
                rawOffsetToken
            }
            if (!isValidMarkName(name) || rawOffset.isEmpty()) {
                throw IllegalArgumentException(
                    "$label: invalid mark time '$raw'; expected MARK, MARK+SECONDS, or MARK-SECONDS"
                )
            }
            if (rawOffset[0] == '+' || rawOffset[0] == '-' || !isStrictDecimalNumber(rawOffset)) {
                throw IllegalArgumentException(
                    "$label: invalid mark time '$raw'; offset must be a non-negative decimal number"
                )
            }
            val mag = rawOffset.toDoubleOrNull()
                ?: throw IllegalArgumentException(
                    "$label: invalid mark offset in '$raw'; expected finite non-negative seconds"
                )
            if (!mag.isFinite() || mag < 0.0 || mag > MAX_SECONDS) {
                throw IllegalArgumentException(
                    "$label: mark offset in '$raw' must be in [0, $MAX_SECONDS]"
                )
            }
            val signedOffset = sign * mag
            return MarkOffset(name, if (signedOffset == 0.0) 0.0 else signedOffset)
        }

        private fun isStrictDecimalNumber(s: String): Boolean {
            if (s.isEmpty()) return false
            var i = if (s[0] == '+') 1 else 0
            if (i >= s.length) return false
            var hasDigit = false
            while (i < s.length && s[i] in '0'..'9') {
                hasDigit = true
                i++
            }
            if (i < s.length && s[i] == '.') {
                i++
                while (i < s.length && s[i] in '0'..'9') {
                    hasDigit = true
                    i++
                }
            }
            if (!hasDigit) return false
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                var expDigits = false
                while (i < s.length && s[i] in '0'..'9') {
                    expDigits = true
                    i++
                }
                if (!expDigits) return false
            }
            return i == s.length
        }
    }
}

/** Platform-agnostic host operations driven by [runUnifiedShotTimeline]. */
internal interface TimelineHostAdapter {
    val virtualTimeSeconds: Double
    fun stepTo(targetSeconds: Double, fps: Double)
    fun performSingleFrame()
    fun dispatchScriptEvent(event: ScriptEvent, fps: Double)
    fun settle(maxPasses: Int, fps: Double, settleReady: (() -> Boolean)?): Boolean
    fun captureFrame(applyChrome: Boolean): Pair<RgbaImage, List<String>>
    fun captureSemantics(): SemanticsTreeSnapshot
}

/**
 * Executes a single unified monotonic virtual-clock timeline combining scripted input events,
 * symbolic `"mark"` timestamps (resolved dynamically when marks fire after `await_key` or
 * statically for negative offsets), `--frames`/`--strip` contact-sheet capture, `--tree-at`
 * semantics dumps, and the main `--at`/`--snap` frame capture.
 *
 * Shared by both [SkikoSnapshotEngine] and [AndroidSnapshotEngine] so Desktop Native, Desktop JVM,
 * and Real Android behave identically down to the frame.
 */
internal fun runUnifiedShotTimeline(
    host: TimelineHostAdapter,
    screen: SnapshotScreen,
    shot: ResolvedShot,
    events: List<ScriptEvent>,
    maxSettlePasses: Int,
    isReusedHost: Boolean,
    captureStripFrames: Boolean,
    cropFrame: (RgbaImage, SemanticsTreeSnapshot, MutableList<String>) -> RgbaImage,
): ShotCaptureOutput {
    val warnings = ArrayList<String>()
    val safeFps = shot.fps.takeIf { it.isFinite() && it > 0.0 } ?: 60.0
    val eps = 1e-9

    // Index all static script marks and reject duplicate mark names.
    val staticMarks = LinkedHashMap<String, Double>()
    for (ev in events) {
        if (ev is ScriptEvent.Mark) {
            if (staticMarks.containsKey(ev.name)) {
                throw IllegalArgumentException("Duplicate script mark '${ev.name}'")
            }
            staticMarks[ev.name] = ev.timeSeconds
        }
    }

    fun availableMarksSummary(): String =
        if (staticMarks.isEmpty()) "none" else staticMarks.keys.joinToString(", ")

    fun validateMarkSpec(spec: SnapshotTimeSpec, label: String) {
        if (spec is SnapshotTimeSpec.MarkOffset) {
            val base = staticMarks[spec.markName]
                ?: throw IllegalArgumentException(
                    "$label: no mark '${spec.markName}' in the script (marks: ${availableMarksSummary()})"
                )
            if (spec.offsetSeconds < 0.0) {
                val resolved = base + spec.offsetSeconds
                if (resolved < -eps) {
                    throw IllegalArgumentException(
                        "$label: mark time '${spec.markName}${spec.offsetSeconds}' resolves before 0.0s (${round3(resolved)}s)"
                    )
                }
            }
            val staticMax = base + spec.offsetSeconds
            if (staticMax > SnapshotTimeSpec.MAX_SECONDS) {
                throw IllegalArgumentException(
                    "$label: mark time exceeds maximum duration of ${SnapshotTimeSpec.MAX_SECONDS}s"
                )
            }
        }
    }

    // Parse & validate all time specs upfront.
    val atSpec: SnapshotTimeSpec? = when {
        shot.atSpec != null -> SnapshotTimeSpec.parse(shot.atSpec, "at").also { validateMarkSpec(it, "at") }
        shot.hasExplicitAt || shot.atSeconds > 0.0 -> SnapshotTimeSpec.Seconds(shot.atSeconds)
        else -> null
    }
    val startSpec: SnapshotTimeSpec = if (shot.startSpec != null) {
        SnapshotTimeSpec.parse(shot.startSpec, "start").also { validateMarkSpec(it, "start") }
    } else {
        SnapshotTimeSpec.Seconds(shot.startSeconds)
    }
    val treeSpecs: List<SnapshotTimeSpec> = if (shot.treeAtSpecs.isNotEmpty()) {
        shot.treeAtSpecs.mapIndexed { i, raw ->
            SnapshotTimeSpec.parse(raw, "tree_at[$i]").also { validateMarkSpec(it, "tree_at[$i]") }
        }
    } else {
        shot.treeAtSeconds.map { SnapshotTimeSpec.Seconds(it) }
    }

    val totalFrames = if (captureStripFrames) (shot.frames ?: 0).coerceAtLeast(0) else 0
    val frameStepSeconds = shot.every.coerceAtLeast(1).toDouble() / safeFps

    // Pending filmstrip state.
    var resolvedStartSeconds: Double? = when (startSpec) {
        is SnapshotTimeSpec.Seconds -> startSpec.value
        is SnapshotTimeSpec.MarkOffset -> if (startSpec.offsetSeconds < 0.0) {
            (staticMarks[startSpec.markName]!! + startSpec.offsetSeconds).coerceAtLeast(0.0)
        } else {
            null
        }
    }
    var nextFrameIndex = 0
    var lastStripFrameClock = Double.NaN
    val stripFrames = ArrayList<RgbaImage>(totalFrames)

    // Pending tree-at samples: static/numeric ones are scheduled immediately, non-negative mark ones activate on mark.
    class PendingTreeSample(
        val spec: SnapshotTimeSpec,
        var scheduledTime: Double?,
        var captured: Boolean = false,
    )
    val pendingTrees = treeSpecs.map { spec ->
        val initialTime = when (spec) {
            is SnapshotTimeSpec.Seconds -> spec.value
            is SnapshotTimeSpec.MarkOffset -> if (spec.offsetSeconds < 0.0) {
                (staticMarks[spec.markName]!! + spec.offsetSeconds).coerceAtLeast(0.0)
            } else {
                null
            }
        }
        PendingTreeSample(spec = spec, scheduledTime = initialTime)
    }
    val treeSamples = ArrayList<Pair<Double, SemanticsTreeSnapshot>>(pendingTrees.size)

    // Pending main shot capture.
    // When no explicit --at was passed on a scripted or filmstrip shot, capture main AFTER all script
    // events and strip frames complete (preserving Rune & legacy scripted/filmstrip behavior).
    val captureMainAfterTimeline = atSpec == null && (events.isNotEmpty() || totalFrames > 0)
    var resolvedMainTime: Double? = when (atSpec) {
        is SnapshotTimeSpec.Seconds -> atSpec.value
        is SnapshotTimeSpec.MarkOffset -> if (atSpec.offsetSeconds < 0.0) {
            (staticMarks[atSpec.markName]!! + atSpec.offsetSeconds).coerceAtLeast(0.0)
        } else {
            null
        }
        null -> if (captureMainAfterTimeline) null else shot.atSeconds
    }
    var mainImage: RgbaImage? = null
    var mainAlreadyCropped = false
    var mainTree: SemanticsTreeSnapshot? = null
    var mainCaptured = false

    fun activateMark(markName: String, atTime: Double) {
        if (resolvedStartSeconds == null && startSpec is SnapshotTimeSpec.MarkOffset && startSpec.markName == markName) {
            resolvedStartSeconds = (atTime + startSpec.offsetSeconds).coerceAtLeast(0.0)
        }
        for (sample in pendingTrees) {
            if (sample.scheduledTime == null && sample.spec is SnapshotTimeSpec.MarkOffset && sample.spec.markName == markName) {
                sample.scheduledTime = (atTime + sample.spec.offsetSeconds).coerceAtLeast(0.0)
            }
        }
        if (resolvedMainTime == null && atSpec is SnapshotTimeSpec.MarkOffset && atSpec.markName == markName) {
            resolvedMainTime = (atTime + atSpec.offsetSeconds).coerceAtLeast(0.0)
        }
    }

    fun nextStripFrameTime(): Double? {
        if (nextFrameIndex >= totalFrames) return null
        val start = resolvedStartSeconds ?: return null
        return start + nextFrameIndex.toDouble() * frameStepSeconds
    }

    fun earliestPendingTree(): PendingTreeSample? {
        var best: PendingTreeSample? = null
        for (sample in pendingTrees) {
            if (sample.captured) continue
            val t = sample.scheduledTime ?: continue
            if (best == null || t < best.scheduledTime!! - eps) {
                best = sample
            }
        }
        return best
    }

    fun hasFutureNonMainCaptures(fromEventIdx: Int): Boolean {
        if (nextFrameIndex < totalFrames) return true
        if (pendingTrees.any { !it.captured }) return true
        for (k in fromEventIdx until events.size) {
            val ev = events[k]
            if (ev is ScriptEvent.SnapNow || ev is ScriptEvent.TreeNow) return true
        }
        return false
    }

    fun hasFutureWorkAfter(fromEventIdx: Int): Boolean =
        !mainCaptured || hasFutureNonMainCaptures(fromEventIdx)

    var eventIdx = 0

    // Main unified monotonic timeline loop.
    // Tie-breaking at identical timestamps (within eps):
    //   0 = ScriptEvent (matches Rune: events with t <= frame_t dispatch before capturing that frame)
    //   1 = tree_at sample
    //   2 = filmstrip frame
    //   3 = main shot capture (last so --settle does not shift same-timestamp trees/frames)
    while (true) {
        val moreEvents = eventIdx < events.size
        // When captureMainAfterTimeline is true, schedule main once all script events, strip frames,
        // and tree_at samples have completed.
        if (captureMainAfterTimeline &&
            !moreEvents &&
            nextFrameIndex >= totalFrames &&
            pendingTrees.all { it.captured } &&
            resolvedMainTime == null &&
            !mainCaptured
        ) {
            resolvedMainTime = host.virtualTimeSeconds
        }

        // Determine if any remaining script events actually need to run:
        // Always run remaining events if main hasn't been captured yet, or if a filmstrip/tree/SnapNow/TreeNow
        // still depends on them.
        val needMoreEvents = moreEvents && hasFutureWorkAfter(eventIdx)
        val nextEventTime = if (needMoreEvents) events[eventIdx].timeSeconds else null
        val nextTreeSample = earliestPendingTree()
        val nextTreeTime = nextTreeSample?.scheduledTime
        val nextFrameTime = nextStripFrameTime()
        val nextMainTime = if (!mainCaptured) resolvedMainTime else null

        // Pick earliest due item across all 4 timelines.
        var bestKind = -1
        var bestTime = Double.POSITIVE_INFINITY

        fun consider(kind: Int, time: Double?) {
            if (time == null) return
            if (bestKind == -1 || time < bestTime - eps || (abs(time - bestTime) <= eps && kind < bestKind)) {
                bestKind = kind
                bestTime = time
            }
        }

        consider(0, nextEventTime)
        consider(1, nextTreeTime)
        consider(2, nextFrameTime)
        consider(3, nextMainTime)

        if (bestKind == -1) {
            break
        }

        // Advance host clock monotonically (never backward).
        if (bestTime > host.virtualTimeSeconds + eps) {
            host.stepTo(bestTime, safeFps)
        }

        when (bestKind) {
            0 -> {
                val ev = events[eventIdx++]
                if (ev is ScriptEvent.Mark) {
                    activateMark(ev.name, host.virtualTimeSeconds)
                } else {
                    host.dispatchScriptEvent(ev, safeFps)
                    host.performSingleFrame()
                }
            }
            1 -> {
                val sample = nextTreeSample!!
                if (bestTime < host.virtualTimeSeconds - eps) {
                    warnings.add(
                        "tree_at timestamp (${round3(bestTime)}s) is behind current virtual clock (${round3(host.virtualTimeSeconds)}s)"
                    )
                }
                treeSamples.add(host.virtualTimeSeconds to host.captureSemantics())
                sample.captured = true
            }
            2 -> {
                if (nextFrameIndex == 0 && bestTime < host.virtualTimeSeconds - eps) {
                    warnings.add(
                        "start timestamp (${round3(bestTime)}s) is behind current virtual clock (${round3(host.virtualTimeSeconds)}s)"
                    )
                }
                // Ensure frame is pumped if multiple frames fall at the same instant or start == 0.
                if (nextFrameIndex == 0 && host.virtualTimeSeconds == 0.0 && events.isEmpty()) {
                    host.performSingleFrame()
                }
                val (frameImg, chromeWarn) = host.captureFrame(applyChrome = shot.chrome)
                warnings.addAll(chromeWarn)
                val tile = if (shot.crops.isNotEmpty()) {
                    val treeAtFrame = host.captureSemantics()
                    cropFrame(frameImg, treeAtFrame, warnings)
                } else {
                    frameImg
                }
                stripFrames.add(tile)
                lastStripFrameClock = host.virtualTimeSeconds
                nextFrameIndex++
            }
            3 -> {
                if (bestTime < host.virtualTimeSeconds - eps) {
                    warnings.add(
                        "at timestamp (${round3(bestTime)}s) is behind current virtual clock (${round3(host.virtualTimeSeconds)}s)"
                    )
                }
                val hasLaterCaptures = hasFutureNonMainCaptures(eventIdx)
                val canReuseLastStripFrame = captureMainAfterTimeline &&
                    shot.outPath == null &&
                    !shot.settle &&
                    stripFrames.isNotEmpty() &&
                    lastStripFrameClock.isFinite() &&
                    abs(host.virtualTimeSeconds - lastStripFrameClock) <= eps
                if (canReuseLastStripFrame) {
                    mainImage = stripFrames.last()
                    mainAlreadyCropped = true
                    mainTree = host.captureSemantics()
                    mainCaptured = true
                } else {
                    if (shot.settle) {
                        if (hasLaterCaptures) {
                            warnings.add("skipping settle before main capture because later timeline captures are pending")
                        } else if (!host.settle(maxPasses = maxSettlePasses, fps = safeFps, settleReady = screen.settleReady)) {
                            warnings.add("settle did not converge within ${shot.maxSettleDurationSeconds}s ($maxSettlePasses passes)")
                        }
                    } else if (!isReusedHost && events.isEmpty() && bestTime == 0.0 && stripFrames.isEmpty()) {
                        host.performSingleFrame()
                    }
                    val (img, chromeWarn) = host.captureFrame(applyChrome = shot.chrome)
                    warnings.addAll(chromeWarn)
                    mainImage = img
                    mainAlreadyCropped = false
                    mainTree = host.captureSemantics()
                    mainCaptured = true
                }
            }
        }
    }

    // Fallback safety: if main was never captured (for example a degenerate empty schedule), capture now.
    if (!mainCaptured) {
        if (shot.settle && !host.settle(maxPasses = maxSettlePasses, fps = safeFps, settleReady = screen.settleReady)) {
            warnings.add("settle did not converge within ${shot.maxSettleDurationSeconds}s ($maxSettlePasses passes)")
        }
        val (img, chromeWarn) = host.captureFrame(applyChrome = shot.chrome)
        warnings.addAll(chromeWarn)
        mainImage = img
        mainAlreadyCropped = false
        mainTree = host.captureSemantics()
    }

    val rawImage = mainImage!!
    val finalTree = mainTree!!
    val outputImage = if (!mainAlreadyCropped && shot.crops.isNotEmpty()) {
        cropFrame(rawImage, finalTree, warnings)
    } else {
        rawImage
    }
    val audit = if (shot.a11yAuditPath != null) auditAccessibility(finalTree) else null

    return ShotCaptureOutput(
        image = outputImage,
        tree = finalTree,
        audit = audit,
        stripFrames = stripFrames,
        treeSnapshots = treeSamples,
        warnings = warnings,
    )
}
