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

@file:OptIn(ExperimentalAtomicApi::class)

package org.jetbrains.compose.snapshot.inspect

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.roundToInt
import org.jetbrains.compose.snapshot.JsonValue
import org.jetbrains.compose.snapshot.PixelRect
import org.jetbrains.compose.snapshot.ScriptEvent
import org.jetbrains.compose.snapshot.SemanticsTreeSnapshot
import org.jetbrains.compose.snapshot.SnapshotCatalog
import org.jetbrains.compose.snapshot.SnapshotIo
import org.jetbrains.compose.snapshot.SnapshotScriptParser
import org.jetbrains.compose.snapshot.auditAccessibility
import org.jetbrains.compose.snapshot.computeTreeDiff
import org.jetbrains.compose.snapshot.cropRgba
import org.jetbrains.compose.snapshot.findNodes
import org.jetbrains.compose.snapshot.jsonArray
import org.jetbrains.compose.snapshot.jsonObject
import org.jetbrains.compose.snapshot.resolveNodeByKey
import org.jetbrains.compose.snapshot.round2

/** Live Compose window/host bridge registered with [InspectCoordinator]. */
interface LiveInspectTarget {
    val windowKey: String
    val widthDp: Float
    val heightDp: Float
    val scale: Float
    val isDark: Boolean
    val presentedFrame: Long
    val isIdle: Boolean
    fun captureSemanticsTree(): SemanticsTreeSnapshot
    fun captureRgba(cropPx: PixelRect? = null): org.jetbrains.compose.snapshot.RgbaImage?
    fun dispatchScriptEvents(events: List<ScriptEvent>): Int
    fun performSemanticAction(nodeId: Int?, key: String?, action: String, text: String?): Boolean
    fun resize(widthDp: Float, heightDp: Float): Boolean
    fun setAppearance(dark: Boolean?, fontScale: Float?, reduceMotion: Boolean?): Boolean
    fun setClockMode(virtual: Boolean): Boolean
    fun advanceVirtualClock(seconds: Double): Boolean
    fun requestQuit()
}

private data class WindowRecord(
    val target: LiveInspectTarget,
    val revision: Long = 0L,
    val lastTree: SemanticsTreeSnapshot? = null,
    val virtualClock: Boolean = false,
)

private const val MAX_WAIT_POLL_MS: Long = 20L
private const val NANOS_PER_SECOND: Double = 1_000_000_000.0
private const val NANOS_PER_MS: Long = 1_000_000L
private const val ERR_INTERNAL: Int = -32603

/**
 * Thread-safe JSON-RPC 2.0 coordinator implementing the `compose-inspect` v2 protocol across
 * registered [LiveInspectTarget] windows and an optional [SnapshotCatalog].
 */
class InspectCoordinator(
    val appName: String,
    val catalog: SnapshotCatalog? = null,
    private val transportLabel: String = PlatformInspectTransport.defaultTransportName,
    private val onWaitPauseMs: ((Long) -> Unit)? = ::inspectSleepMs,
) {
    private val windowsRef = AtomicReference<Map<String, WindowRecord>>(emptyMap())
    private val activeTransportRef = AtomicReference(transportLabel)
    private val shutdownRequestedRef = AtomicBoolean(false)

    val isShutdownRequested: Boolean get() = shutdownRequestedRef.load()

    /** Registers or replaces a live window target by [LiveInspectTarget.windowKey]. */
    fun registerWindow(target: LiveInspectTarget) {
        updateWindows { current ->
            val updated = LinkedHashMap<String, WindowRecord>(current.size + 1)
            updated.putAll(current)
            val prev = current[target.windowKey]
            updated[target.windowKey] = if (prev != null && prev.target === target) {
                prev
            } else {
                WindowRecord(target = target)
            }
            updated
        }
    }

    /** Removes the window with [windowKey] from the live registry. */
    fun unregisterWindow(windowKey: String) {
        updateWindows { current ->
            if (windowKey !in current) return@updateWindows current
            val updated = LinkedHashMap<String, WindowRecord>(current.size)
            for ((k, v) in current) {
                if (k != windowKey) updated[k] = v
            }
            updated
        }
    }

    /** Starts an IPC server on [endpoint] bound to this coordinator's [handleLine]. */
    fun startServer(endpoint: String): InspectServerHandle {
        val handle = PlatformInspectTransport.createServer(endpoint) { line ->
            handleLine(line)
        }
        activeTransportRef.store(handle.transportName)
        return handle
    }

    /**
     * Parses and dispatches a single newline-delimited JSON-RPC 2.0 request line.
     * Returns `null` for blank lines and notifications without an `"id"` field.
     */
    fun handleLine(line: String): String? {
        return when (val outcome = parseRequestLine(line)) {
            InspectParseOutcome.Empty -> null
            is InspectParseOutcome.Error -> outcome.responseJson
            is InspectParseOutcome.Request -> {
                if (shutdownRequestedRef.load() && outcome.method != "hello" && outcome.method != "windows") {
                    return outcome.id?.let {
                        errorResponse(it, ERR_SHUTDOWN, "inspect server is shutting down")
                    }
                }
                if (outcome.id == null) {
                    // Notifications produce no response; ignore pure read-only wait calls.
                    if (outcome.method != "wait") {
                        try {
                            when (dispatch(outcome.method, outcome.params)) {
                                is DispatchResult.Ok, is DispatchResult.Err -> Unit
                            }
                        } catch (_: Exception) {
                            // Notifications produce no error reply.
                        }
                    }
                    null
                } else {
                    try {
                        when (val res = dispatch(outcome.method, outcome.params)) {
                            is DispatchResult.Ok -> successResponse(outcome.id, res.value)
                            is DispatchResult.Err -> errorResponse(outcome.id, res.code, res.message, res.data)
                        }
                    } catch (e: Exception) {
                        errorResponse(
                            outcome.id,
                            ERR_INTERNAL,
                            "internal error: ${e.message ?: e::class.simpleName}",
                        )
                    }
                }
            }
        }
    }

    private sealed class DispatchResult {
        data class Ok(val value: JsonValue) : DispatchResult()
        data class Err(val code: Int, val message: String, val data: JsonValue? = null) : DispatchResult()
    }

    private fun dispatch(method: String, params: JsonValue.JsonObject): DispatchResult {
        return when (method) {
            "hello" -> handleHello()
            "windows" -> handleWindows()
            "screens" -> handleScreens()
            "tree" -> handleTree(params)
            "tree.diff" -> handleTreeDiff(params)
            "a11y.audit" -> handleA11yAudit(params)
            "find" -> handleFind(params)
            "snap" -> handleSnap(params)
            "input" -> handleInput(params)
            "action" -> handleAction(params)
            "wait" -> handleWait(params)
            "clock" -> handleClock(params)
            "window.resize" -> handleWindowResize(params)
            "window.appearance" -> handleWindowAppearance(params)
            "quit" -> handleQuit(params)
            else -> DispatchResult.Err(ERR_METHOD_NOT_FOUND, "unknown method '$method'")
        }
    }

    private fun handleHello(): DispatchResult {
        val map = windowsRef.load()
        val keys = map.keys.toList()
        val firstFrame = map.values.firstOrNull()?.target?.presentedFrame ?: 0L
        return DispatchResult.Ok(
            buildHelloResult(
                transport = activeTransportRef.load(),
                appName = appName,
                windowKeys = keys,
                defaultWindow = keys.firstOrNull(),
                screenCount = catalog?.screens?.size ?: 0,
                frame = firstFrame,
            )
        )
    }

    private fun handleWindows(): DispatchResult {
        val map = windowsRef.load()
        return DispatchResult.Ok(
            jsonObject {
                put("count", map.size)
                putArray("windows") {
                    for (rec in map.values) {
                        val t = rec.target
                        addObject {
                            put("key", t.windowKey)
                            put("widthDp", round2(t.widthDp))
                            put("heightDp", round2(t.heightDp))
                            put("scale", t.scale.toDouble())
                            put("isDark", t.isDark)
                            put("presentedFrame", t.presentedFrame)
                            put("idle", t.isIdle)
                            put("revision", rec.revision)
                            put("clockMode", if (rec.virtualClock) "virtual" else "wall")
                        }
                    }
                }
            }
        )
    }

    private fun handleScreens(): DispatchResult {
        val cat = catalog ?: return DispatchResult.Ok(
            jsonObject {
                put("appName", appName)
                putArray("screens") {}
            }
        )
        return DispatchResult.Ok(cat.toManifestJson())
    }

    private fun handleTree(params: JsonValue.JsonObject): DispatchResult {
        val rec = when (val lookup = resolveWindowOrError(params)) {
            is WindowLookup.Found -> lookup.record
            is WindowLookup.Error -> return lookup.err
        }
        val tree = try {
            rec.target.captureSemanticsTree()
        } catch (t: Throwable) {
            return DispatchResult.Err(ERR_CAPTURE, "failed to capture semantics tree: ${t.message ?: t::class.simpleName}")
        }
        val newRevision = commitTreeSnapshot(rec.target.windowKey, tree)
            ?: return DispatchResult.Err(ERR_WINDOW, "window '${rec.target.windowKey}' was closed")
        return DispatchResult.Ok(
            jsonObject {
                put("window", rec.target.windowKey)
                put("revision", newRevision)
                put("frame", rec.target.presentedFrame)
                put("tree", tree.toJson())
            }
        )
    }

    private fun handleTreeDiff(params: JsonValue.JsonObject): DispatchResult {
        val rec = when (val lookup = resolveWindowOrError(params)) {
            is WindowLookup.Found -> lookup.record
            is WindowLookup.Error -> return lookup.err
        }
        val current = try {
            rec.target.captureSemanticsTree()
        } catch (t: Throwable) {
            return DispatchResult.Err(ERR_CAPTURE, "failed to capture semantics tree: ${t.message ?: t::class.simpleName}")
        }
        val (previous, newRevision) = swapTreeSnapshot(rec.target.windowKey, current)
            ?: return DispatchResult.Err(ERR_WINDOW, "window '${rec.target.windowKey}' was closed")
        val diffObj = computeTreeDiff(previous, current, newRevision).asObjectOrNull()
        return DispatchResult.Ok(
            jsonObject {
                put("window", rec.target.windowKey)
                put("frame", rec.target.presentedFrame)
                if (diffObj != null) {
                    for ((k, v) in diffObj.entries) {
                        put(k, v)
                    }
                } else {
                    put("revision", newRevision)
                }
            }
        )
    }

    private fun handleA11yAudit(params: JsonValue.JsonObject): DispatchResult {
        val rec = when (val lookup = resolveWindowOrError(params)) {
            is WindowLookup.Found -> lookup.record
            is WindowLookup.Error -> return lookup.err
        }
        val minTargetRaw = params["minTargetDp"] ?: params["minTargetSize"]
        val minTargetDp: Float? = if (minTargetRaw == null || minTargetRaw is JsonValue.JsonNull) {
            null
        } else {
            val d = minTargetRaw.asDoubleOrNull()
                ?.takeIf { it.isFinite() && it >= 0.0 && it <= MAX_RESIZE_DIMENSION.toDouble() }
                ?: return DispatchResult.Err(
                    ERR_INVALID_PARAMS,
                    "a11y.audit 'minTargetDp' must be a finite number in [0, $MAX_RESIZE_DIMENSION]"
                )
            d.toFloat()
        }

        val disabledRulesRaw = params["disabledRules"] ?: params["disable"]
        val disabledRules: Set<String> = when (disabledRulesRaw) {
            null, JsonValue.JsonNull -> emptySet()
            is JsonValue.JsonArray -> {
                val set = LinkedHashSet<String>()
                for (item in disabledRulesRaw.items) {
                    val rule = item.asStringOrNull()?.takeIf { it.isNotBlank() }
                        ?: return DispatchResult.Err(
                            ERR_INVALID_PARAMS,
                            "a11y.audit 'disabledRules' entries must be non-empty strings"
                        )
                    set.add(rule)
                }
                set
            }
            else -> return DispatchResult.Err(
                ERR_INVALID_PARAMS,
                "a11y.audit 'disabledRules' must be an array of rule names"
            )
        }

        val tree = try {
            rec.target.captureSemanticsTree()
        } catch (t: Throwable) {
            return DispatchResult.Err(ERR_CAPTURE, "failed to capture semantics tree: ${t.message ?: t::class.simpleName}")
        }
        val report = auditAccessibility(tree, minTouchTargetDp = minTargetDp, disabledRules = disabledRules)
        return DispatchResult.Ok(
            jsonObject {
                put("window", rec.target.windowKey)
                put("frame", rec.target.presentedFrame)
                put("revision", rec.revision)
                put("passed", report.passed)
                put("errorCount", report.errorCount)
                put("warningCount", report.warningCount)
                putArray("issues") { report.issues.forEach { add(it.toJson()) } }
            }
        )
    }

    private fun handleFind(params: JsonValue.JsonObject): DispatchResult {
        val rec = when (val lookup = resolveWindowOrError(params)) {
            is WindowLookup.Found -> lookup.record
            is WindowLookup.Error -> return lookup.err
        }
        val role = optionalNonEmptyString(params, "role")
            ?: if (hasNonNullField(params, "role")) {
                return DispatchResult.Err(ERR_INVALID_PARAMS, "find 'role' must be a non-empty string")
            } else {
                null
            }
        val testTag = optionalNonEmptyString(params, "testTag")
            ?: if (hasNonNullField(params, "testTag")) {
                return DispatchResult.Err(ERR_INVALID_PARAMS, "find 'testTag' must be a non-empty string")
            } else {
                null
            }
        val key = optionalNonEmptyString(params, "key")
            ?: if (hasNonNullField(params, "key")) {
                return DispatchResult.Err(ERR_INVALID_PARAMS, "find 'key' must be a non-empty string")
            } else {
                null
            }
        val text = optionalNonEmptyString(params, "text")
            ?: if (hasNonNullField(params, "text")) {
                return DispatchResult.Err(ERR_INVALID_PARAMS, "find 'text' must be a non-empty string")
            } else {
                null
            }
        val clickableOnly = when (val raw = params["clickableOnly"]) {
            null, JsonValue.JsonNull -> false
            else -> raw.asBoolOrNull()
                ?: return DispatchResult.Err(ERR_INVALID_PARAMS, "find 'clickableOnly' must be a boolean")
        }

        val tree = try {
            rec.target.captureSemanticsTree()
        } catch (t: Throwable) {
            return DispatchResult.Err(ERR_CAPTURE, "failed to capture semantics tree: ${t.message ?: t::class.simpleName}")
        }

        var matches = findNodes(
            tree = tree,
            role = role,
            testTag = testTag,
            textContains = text,
            clickableOnly = clickableOnly,
        )
        if (key != null) {
            val suffix = "/$key"
            matches = matches.filter { it.testTag == key || it.path == key || it.path.endsWith(suffix) }
        }
        return DispatchResult.Ok(
            jsonObject {
                put("window", rec.target.windowKey)
                put("frame", rec.target.presentedFrame)
                put("revision", rec.revision)
                put("count", matches.size)
                putArray("nodes") { matches.forEach { add(it.toJson()) } }
            }
        )
    }

    private fun handleSnap(params: JsonValue.JsonObject): DispatchResult {
        val rec = when (val lookup = resolveWindowOrError(params)) {
            is WindowLookup.Found -> lookup.record
            is WindowLookup.Error -> return lookup.err
        }
        val inline = when (val raw = params["inline"]) {
            null, JsonValue.JsonNull -> false
            else -> raw.asBoolOrNull()
                ?: return DispatchResult.Err(ERR_INVALID_PARAMS, "snap 'inline' must be a boolean")
        }
        val path = optionalNonEmptyString(params, "path")
        if (hasNonNullField(params, "path") && path == null) {
            return DispatchResult.Err(ERR_INVALID_PARAMS, "snap 'path' must be a non-empty string")
        }
        if (path == null && !inline) {
            return DispatchResult.Err(ERR_INVALID_PARAMS, "snap requires 'path' or 'inline': true")
        }
        if (path != null && ('\u0000' in path || path.any { it.isISOControl() })) {
            return DispatchResult.Err(ERR_INVALID_PARAMS, "snap 'path' must not contain control characters or NUL bytes")
        }

        val target = rec.target
        val scale = target.scale.takeIf { it.isFinite() && it > 0f } ?: 1f
        val fullMaxW = (target.widthDp * scale).roundToInt().coerceAtLeast(1)
        val fullMaxH = (target.heightDp * scale).roundToInt().coerceAtLeast(1)

        val rectVal = params["rect"]
        val keyVal = params["key"] ?: params["testTag"]
        if (rectVal != null && rectVal !is JsonValue.JsonNull && keyVal != null && keyVal !is JsonValue.JsonNull) {
            return DispatchResult.Err(ERR_INVALID_PARAMS, "snap accepts either 'rect' or 'key'/'testTag', not both")
        }

        val cropPx: PixelRect? = when {
            rectVal != null && rectVal !is JsonValue.JsonNull -> {
                val arr = rectVal.asArrayOrNull()
                if (arr == null || arr.items.size != 4) {
                    return DispatchResult.Err(ERR_INVALID_PARAMS, "snap 'rect' must be [x, y, width, height] in dp")
                }
                val coords = FloatArray(4)
                for (i in 0 until 4) {
                    val d = arr.items[i].asDoubleOrNull()
                    val f = d?.toFloat()
                    if (d == null || !d.isFinite() || f == null || !f.isFinite()) {
                        return DispatchResult.Err(ERR_INVALID_PARAMS, "snap 'rect' entries must be finite numbers")
                    }
                    coords[i] = f
                }
                if (coords[2] <= 0f || coords[3] <= 0f) {
                    return DispatchResult.Err(ERR_INVALID_PARAMS, "snap 'rect' width and height must be positive")
                }
                PixelRect.fromDpRoundedOut(coords[0], coords[1], coords[2], coords[3], scale, fullMaxW, fullMaxH)
                    ?: return DispatchResult.Err(ERR_CAPTURE, "snap 'rect' lies outside viewport bounds")
            }
            keyVal != null && keyVal !is JsonValue.JsonNull -> {
                val key = keyVal.asStringOrNull()?.takeIf { it.isNotEmpty() }
                    ?: return DispatchResult.Err(ERR_INVALID_PARAMS, "snap 'key'/'testTag' must be a non-empty string")
                val tree = try {
                    target.captureSemanticsTree()
                } catch (t: Throwable) {
                    return DispatchResult.Err(ERR_CAPTURE, "failed to capture semantics tree for snap crop: ${t.message}")
                }
                val node = resolveNodeByKey(tree, key)
                    ?: return DispatchResult.Err(ERR_CAPTURE, "snap node '$key' not found in semantics tree")
                val b = node.boundsDp
                if (b.size < 4 || b[2] <= 0.0 || b[3] <= 0.0) {
                    return DispatchResult.Err(ERR_CAPTURE, "snap node '$key' has empty bounds")
                }
                PixelRect.fromDpRoundedOut(
                    xDp = b[0].toFloat(),
                    yDp = b[1].toFloat(),
                    widthDp = b[2].toFloat(),
                    heightDp = b[3].toFloat(),
                    scale = scale,
                    maxW = fullMaxW,
                    maxH = fullMaxH,
                ) ?: return DispatchResult.Err(ERR_CAPTURE, "snap node '$key' lies outside viewport bounds")
            }
            else -> null
        }

        val captured = try {
            target.captureRgba(cropPx)
        } catch (t: Throwable) {
            return DispatchResult.Err(ERR_CAPTURE, "failed to capture screenshot: ${t.message ?: t::class.simpleName}")
        } ?: return DispatchResult.Err(ERR_CAPTURE, "window '${target.windowKey}' returned no frame image")

        val finalImage = if (cropPx != null && (captured.width != cropPx.width || captured.height != cropPx.height)) {
            if (captured.width == fullMaxW && captured.height == fullMaxH) {
                val clamped = cropPx.clampedTo(captured.width, captured.height)
                    ?: return DispatchResult.Err(ERR_CAPTURE, "snap crop rect lies outside captured image ${captured.width}x${captured.height}")
                cropRgba(captured, clamped)
            } else {
                return DispatchResult.Err(
                    ERR_CAPTURE,
                    "captured image size ${captured.width}x${captured.height} does not match requested crop " +
                        "${cropPx.width}x${cropPx.height} or viewport ${fullMaxW}x${fullMaxH}"
                )
            }
        } else {
            captured
        }

        val pngBytes = try {
            SnapshotIo.encodePng(finalImage)
        } catch (t: Throwable) {
            return DispatchResult.Err(ERR_CAPTURE, "failed to encode PNG: ${t.message ?: t::class.simpleName}")
        }

        if (path != null) {
            try {
                SnapshotIo.writeBytesFile(path, pngBytes)
            } catch (t: Throwable) {
                return DispatchResult.Err(ERR_CAPTURE, "failed to write PNG to '$path': ${t.message ?: t::class.simpleName}")
            }
        }

        return DispatchResult.Ok(
            jsonObject {
                put("window", target.windowKey)
                if (path != null) put("path", path)
                put("width", finalImage.width)
                put("height", finalImage.height)
                put("bytes", pngBytes.size)
                put("frame", target.presentedFrame)
                if (inline) {
                    put("pngBase64", encodeBase64(pngBytes))
                }
            }
        )
    }

    private fun handleInput(params: JsonValue.JsonObject): DispatchResult {
        val rec = when (val lookup = resolveWindowOrError(params)) {
            is WindowLookup.Found -> lookup.record
            is WindowLookup.Error -> return lookup.err
        }
        val eventsPayload: JsonValue = when {
            hasNonNullField(params, "events") -> {
                val arr = params["events"]
                if (arr !is JsonValue.JsonArray) {
                    return DispatchResult.Err(ERR_INVALID_PARAMS, "input 'events' must be an array of script events")
                }
                arr
            }
            hasNonNullField(params, "event") -> {
                val ev = params["event"]
                if (ev !is JsonValue.JsonObject) {
                    return DispatchResult.Err(ERR_INVALID_PARAMS, "input 'event' must be a script event object")
                }
                jsonArray { add(ev) }
            }
            else -> {
                val stripped = LinkedHashMap<String, JsonValue>()
                for ((k, v) in params.entries) {
                    if (k != "window" && k != "awaitFrame" && k != "timeout") {
                        stripped[k] = v
                    }
                }
                if (stripped.isEmpty()) {
                    return DispatchResult.Err(ERR_INVALID_PARAMS, "input requires 'events', 'event', or a script event object")
                }
                jsonArray { add(JsonValue.JsonObject(stripped)) }
            }
        }

        val events = try {
            SnapshotScriptParser.parseValue(eventsPayload, maxEvents = MAX_INPUT_EVENTS)
        } catch (e: IllegalArgumentException) {
            return DispatchResult.Err(ERR_INVALID_PARAMS, "invalid input script: ${e.message}")
        }

        val dispatched = try {
            rec.target.dispatchScriptEvents(events)
        } catch (t: Throwable) {
            return DispatchResult.Err(ERR_INPUT, "failed to dispatch input events: ${t.message ?: t::class.simpleName}")
        }
        val newRevision = bumpRevision(rec.target.windowKey)
        return DispatchResult.Ok(
            jsonObject {
                put("window", rec.target.windowKey)
                put("dispatched", dispatched)
                if (newRevision != null) put("revision", newRevision)
                put("frame", rec.target.presentedFrame)
            }
        )
    }

    private fun handleAction(params: JsonValue.JsonObject): DispatchResult {
        val rec = when (val lookup = resolveWindowOrError(params)) {
            is WindowLookup.Found -> lookup.record
            is WindowLookup.Error -> return lookup.err
        }
        val requestedRevision = when (val revVal = params["revision"]) {
            null, JsonValue.JsonNull -> 0L
            else -> revVal.asLongOrNull()?.takeIf { it >= 0L }
                ?: return DispatchResult.Err(ERR_INVALID_PARAMS, "action 'revision' must be a non-negative integer")
        }

        if (requestedRevision != 0L && requestedRevision != rec.revision) {
            return DispatchResult.Err(
                code = ERR_STALE_REVISION,
                message = "stale semantic revision: requested $requestedRevision, current is ${rec.revision}",
                data = jsonObject {
                    put("window", rec.target.windowKey)
                    put("requestedRevision", requestedRevision)
                    put("currentRevision", rec.revision)
                },
            )
        }

        val nodeId: Int? = when (val idVal = params["nodeId"]) {
            null, JsonValue.JsonNull -> null
            else -> idVal.asIntOrNull()?.takeIf { it >= 0 }
                ?: return DispatchResult.Err(ERR_INVALID_PARAMS, "action 'nodeId' must be a non-negative integer")
        }
        val key = optionalNonEmptyString(params, "key")
            ?: if (hasNonNullField(params, "key")) {
                return DispatchResult.Err(ERR_INVALID_PARAMS, "action 'key' must be a non-empty string")
            } else {
                null
            }
        if (nodeId == null && key == null) {
            return DispatchResult.Err(ERR_INVALID_PARAMS, "action requires 'nodeId' or 'key'")
        }
        if (nodeId != null && key != null) {
            return DispatchResult.Err(ERR_INVALID_PARAMS, "action accepts either 'nodeId' or 'key', not both")
        }

        val actionName = optionalNonEmptyString(params, "action")
            ?: return DispatchResult.Err(ERR_INVALID_PARAMS, "action requires a non-empty 'action' string")
        val text = when (val textVal = params["text"]) {
            null, JsonValue.JsonNull -> null
            else -> textVal.asStringOrNull()
                ?: return DispatchResult.Err(ERR_INVALID_PARAMS, "action 'text' must be a string")
        }

        val ok = try {
            rec.target.performSemanticAction(nodeId = nodeId, key = key, action = actionName, text = text)
        } catch (t: Throwable) {
            return DispatchResult.Err(ERR_ACTION_REJECTED, "semantic action failed: ${t.message ?: t::class.simpleName}")
        }
        if (!ok) {
            return DispatchResult.Err(
                code = ERR_ACTION_REJECTED,
                message = "action '$actionName' was rejected by target '${key ?: nodeId}'",
                data = jsonObject {
                    put("window", rec.target.windowKey)
                    put("action", actionName)
                    put("revision", rec.revision)
                },
            )
        }
        val newRevision = bumpRevision(rec.target.windowKey) ?: rec.revision
        return DispatchResult.Ok(
            jsonObject {
                put("ok", true)
                put("window", rec.target.windowKey)
                put("action", actionName)
                put("revision", newRevision)
                put("frame", rec.target.presentedFrame)
            }
        )
    }

    private fun handleWait(params: JsonValue.JsonObject): DispatchResult {
        val rec = when (val lookup = resolveWindowOrError(params)) {
            is WindowLookup.Found -> lookup.record
            is WindowLookup.Error -> return lookup.err
        }
        val key = optionalNonEmptyString(params, "key")
            ?: if (hasNonNullField(params, "key")) {
                return DispatchResult.Err(ERR_INVALID_PARAMS, "wait 'key' must be a non-empty string")
            } else {
                null
            }
        val text = optionalNonEmptyString(params, "text")
            ?: if (hasNonNullField(params, "text")) {
                return DispatchResult.Err(ERR_INVALID_PARAMS, "wait 'text' must be a non-empty string")
            } else {
                null
            }
        val idle = when (val raw = params["idle"]) {
            null, JsonValue.JsonNull -> false
            else -> raw.asBoolOrNull()
                ?: return DispatchResult.Err(ERR_INVALID_PARAMS, "wait 'idle' must be a boolean")
        }
        val targetFrame: Long? = when (val raw = params["frame"]) {
            null, JsonValue.JsonNull -> null
            else -> raw.asLongOrNull()?.takeIf { it >= 0L }
                ?: return DispatchResult.Err(ERR_INVALID_PARAMS, "wait 'frame' must be a non-negative integer")
        }
        val timeoutSeconds: Double = when (val raw = params["timeout"]) {
            null, JsonValue.JsonNull -> DEFAULT_WAIT_TIMEOUT_S
            else -> raw.asDoubleOrNull()
                ?.takeIf { it.isFinite() && it >= 0.0 && it <= MAX_WAIT_TIMEOUT_S }
                ?: return DispatchResult.Err(
                    ERR_INVALID_PARAMS,
                    "wait 'timeout' must be a finite number in [0, $MAX_WAIT_TIMEOUT_S]"
                )
        }
        if (key == null && text == null && !idle && targetFrame == null) {
            return DispatchResult.Err(
                ERR_INVALID_PARAMS,
                "wait requires at least one condition: 'key', 'text', 'idle': true, or 'frame'"
            )
        }

        val startNs = SnapshotIo.monotonicTimeNanos()
        val timeoutNs = (timeoutSeconds * NANOS_PER_SECOND).toLong().coerceAtLeast(0L)
        val target = rec.target
        val windowKey = target.windowKey

        while (true) {
            if (shutdownRequestedRef.load()) {
                return DispatchResult.Err(ERR_SHUTDOWN, "inspect server is shutting down")
            }
            if (windowsRef.load()[windowKey]?.target !== target) {
                return DispatchResult.Err(ERR_WINDOW, "window '$windowKey' was closed")
            }

            val currentFrame = target.presentedFrame
            val currentIdle = target.isIdle
            val frameOk = targetFrame == null || currentFrame >= targetFrame
            val needsPresented = key != null || text != null || idle
            val presentedOk = !needsPresented || currentFrame > 0L
            val idleOk = !idle || currentIdle

            var treeOk = true
            if (frameOk && presentedOk && idleOk && (key != null || text != null)) {
                val tree = try {
                    target.captureSemanticsTree()
                } catch (_: Throwable) {
                    null
                }
                if (tree == null) {
                    treeOk = false
                } else {
                    if (key != null && resolveNodeByKey(tree, key) == null) {
                        treeOk = false
                    }
                    if (treeOk && text != null && findNodes(tree, textContains = text).isEmpty()) {
                        treeOk = false
                    }
                }
            }

            if (frameOk && presentedOk && idleOk && treeOk) {
                val elapsedMs = ((SnapshotIo.monotonicTimeNanos() - startNs).coerceAtLeast(0L)).toDouble() / NANOS_PER_MS
                return DispatchResult.Ok(
                    jsonObject {
                        put("ok", true)
                        put("window", windowKey)
                        put("frame", currentFrame)
                        put("idle", currentIdle)
                        put("elapsedMs", round2(elapsedMs))
                    }
                )
            }

            val nowNs = SnapshotIo.monotonicTimeNanos()
            val elapsedNs = (nowNs - startNs).coerceAtLeast(0L)
            if (elapsedNs >= timeoutNs) {
                val elapsedMs = elapsedNs.toDouble() / NANOS_PER_MS
                return DispatchResult.Err(
                    code = ERR_TIMEOUT,
                    message = "wait condition timed out after ${timeoutSeconds}s",
                    data = jsonObject {
                        put("window", windowKey)
                        put("frame", currentFrame)
                        put("idle", currentIdle)
                        put("elapsedMs", round2(elapsedMs))
                    },
                )
            }

            val remainingMs = ((timeoutNs - elapsedNs) / NANOS_PER_MS).coerceIn(1L, MAX_WAIT_POLL_MS)
            onWaitPauseMs?.invoke(remainingMs)
        }
    }

    private fun handleClock(params: JsonValue.JsonObject): DispatchResult {
        val rec = when (val lookup = resolveWindowOrError(params)) {
            is WindowLookup.Found -> lookup.record
            is WindowLookup.Error -> return lookup.err
        }
        val mode = optionalNonEmptyString(params, "mode")
        if (hasNonNullField(params, "mode") && mode == null) {
            return DispatchResult.Err(ERR_INVALID_PARAMS, "clock 'mode' must be 'wall' or 'virtual'")
        }
        if (mode != null && mode != "wall" && mode != "virtual") {
            return DispatchResult.Err(ERR_INVALID_PARAMS, "clock 'mode' must be 'wall' or 'virtual', got '$mode'")
        }

        val advance: Double? = when (val raw = params["advance"]) {
            null, JsonValue.JsonNull -> null
            else -> raw.asDoubleOrNull()
                ?.takeIf { it.isFinite() && it >= 0.0 && it <= MAX_CLOCK_ADVANCE_S }
                ?: return DispatchResult.Err(
                    ERR_INVALID_PARAMS,
                    "clock 'advance' must be a finite number in [0, $MAX_CLOCK_ADVANCE_S]"
                )
        }

        if (mode == "wall" && advance != null) {
            return DispatchResult.Err(ERR_INVALID_PARAMS, "clock cannot combine 'mode': 'wall' with 'advance'")
        }

        val target = rec.target
        var virtualEnabled = rec.virtualClock
        if (mode != null) {
            val wantVirtual = mode == "virtual"
            val switched = try {
                target.setClockMode(wantVirtual)
            } catch (t: Throwable) {
                return DispatchResult.Err(ERR_CLOCK, "failed to switch clock mode: ${t.message}")
            }
            if (!switched) {
                return DispatchResult.Err(ERR_CLOCK, "window '${target.windowKey}' rejected clock mode '$mode'")
            }
            virtualEnabled = wantVirtual
            setVirtualClockState(target.windowKey, wantVirtual)
        }

        if (advance != null) {
            if (!virtualEnabled) {
                return DispatchResult.Err(ERR_CLOCK, "clock is in wall mode; switch to 'virtual' before advancing")
            }
            val advanced = try {
                target.advanceVirtualClock(advance)
            } catch (t: Throwable) {
                return DispatchResult.Err(ERR_CLOCK, "failed to advance virtual clock: ${t.message}")
            }
            if (!advanced) {
                return DispatchResult.Err(ERR_CLOCK, "window '${target.windowKey}' rejected virtual clock advance")
            }
        }

        val newRevision = if (mode != null || advance != null) bumpRevision(target.windowKey) else null
        return DispatchResult.Ok(
            jsonObject {
                put("ok", true)
                put("window", target.windowKey)
                put("mode", if (virtualEnabled) "virtual" else "wall")
                if (advance != null) put("advancedSeconds", advance)
                if (newRevision != null) put("revision", newRevision)
                put("frame", target.presentedFrame)
            }
        )
    }

    private fun handleWindowResize(params: JsonValue.JsonObject): DispatchResult {
        val rec = when (val lookup = resolveWindowOrError(params)) {
            is WindowLookup.Found -> lookup.record
            is WindowLookup.Error -> return lookup.err
        }
        val widthVal = params["width"] ?: params["widthDp"]
            ?: return DispatchResult.Err(ERR_INVALID_PARAMS, "window.resize requires 'width'")
        val heightVal = params["height"] ?: params["heightDp"]
            ?: return DispatchResult.Err(ERR_INVALID_PARAMS, "window.resize requires 'height'")

        val width = widthVal.asDoubleOrNull()
            ?.takeIf { it.isFinite() && it >= 1.0 && it <= MAX_RESIZE_DIMENSION.toDouble() }
            ?.toFloat()
            ?: return DispatchResult.Err(
                ERR_INVALID_PARAMS,
                "window.resize 'width' must be a finite number in [1, $MAX_RESIZE_DIMENSION]"
            )
        val height = heightVal.asDoubleOrNull()
            ?.takeIf { it.isFinite() && it >= 1.0 && it <= MAX_RESIZE_DIMENSION.toDouble() }
            ?.toFloat()
            ?: return DispatchResult.Err(
                ERR_INVALID_PARAMS,
                "window.resize 'height' must be a finite number in [1, $MAX_RESIZE_DIMENSION]"
            )

        val ok = try {
            rec.target.resize(width, height)
        } catch (t: Throwable) {
            return DispatchResult.Err(ERR_WINDOW, "window resize failed: ${t.message}")
        }
        if (!ok) {
            return DispatchResult.Err(ERR_WINDOW, "window '${rec.target.windowKey}' rejected resize to ${width}x$height dp")
        }
        val newRevision = bumpRevision(rec.target.windowKey)
        return DispatchResult.Ok(
            jsonObject {
                put("ok", true)
                put("window", rec.target.windowKey)
                put("widthDp", round2(width))
                put("heightDp", round2(height))
                if (newRevision != null) put("revision", newRevision)
                put("frame", rec.target.presentedFrame)
            }
        )
    }

    private fun handleWindowAppearance(params: JsonValue.JsonObject): DispatchResult {
        val rec = when (val lookup = resolveWindowOrError(params)) {
            is WindowLookup.Found -> lookup.record
            is WindowLookup.Error -> return lookup.err
        }
        val dark: Boolean? = when {
            hasNonNullField(params, "dark") -> params["dark"]?.asBoolOrNull()
                ?: return DispatchResult.Err(ERR_INVALID_PARAMS, "window.appearance 'dark' must be a boolean")
            hasNonNullField(params, "scheme") -> when (val s = params["scheme"]?.asStringOrNull()) {
                "dark" -> true
                "light" -> false
                else -> return DispatchResult.Err(
                    ERR_INVALID_PARAMS,
                    "window.appearance 'scheme' must be 'dark' or 'light', got '$s'"
                )
            }
            else -> null
        }

        val fontScaleRaw = params["fontScale"] ?: params["textScale"]
        val fontScale: Float? = if (fontScaleRaw == null || fontScaleRaw is JsonValue.JsonNull) {
            null
        } else {
            fontScaleRaw.asDoubleOrNull()
                ?.takeIf { it.isFinite() && it >= 0.25 && it <= 5.0 }
                ?.toFloat()
                ?: return DispatchResult.Err(
                    ERR_INVALID_PARAMS,
                    "window.appearance 'fontScale' must be a finite number in [0.25, 5.0]"
                )
        }

        val reduceMotion: Boolean? = if (hasNonNullField(params, "reduceMotion")) {
            params["reduceMotion"]?.asBoolOrNull()
                ?: return DispatchResult.Err(ERR_INVALID_PARAMS, "window.appearance 'reduceMotion' must be a boolean")
        } else {
            null
        }

        if (dark == null && fontScale == null && reduceMotion == null) {
            return DispatchResult.Err(
                ERR_INVALID_PARAMS,
                "window.appearance requires at least one of 'dark', 'scheme', 'fontScale', or 'reduceMotion'"
            )
        }

        val ok = try {
            rec.target.setAppearance(dark = dark, fontScale = fontScale, reduceMotion = reduceMotion)
        } catch (t: Throwable) {
            return DispatchResult.Err(ERR_WINDOW, "window appearance update failed: ${t.message}")
        }
        if (!ok) {
            return DispatchResult.Err(ERR_WINDOW, "window '${rec.target.windowKey}' rejected appearance patch")
        }
        val newRevision = bumpRevision(rec.target.windowKey)
        return DispatchResult.Ok(
            jsonObject {
                put("ok", true)
                put("window", rec.target.windowKey)
                put("isDark", rec.target.isDark)
                if (fontScale != null) put("fontScale", fontScale.toDouble())
                if (reduceMotion != null) put("reduceMotion", reduceMotion)
                if (newRevision != null) put("revision", newRevision)
                put("frame", rec.target.presentedFrame)
            }
        )
    }

    private fun handleQuit(params: JsonValue.JsonObject): DispatchResult {
        val confirm = when (val raw = params["confirm"]) {
            null, JsonValue.JsonNull -> true
            else -> raw.asBoolOrNull()
                ?: return DispatchResult.Err(ERR_INVALID_PARAMS, "quit 'confirm' must be a boolean")
        }
        if (!confirm) {
            return DispatchResult.Ok(
                jsonObject {
                    put("ok", true)
                    put("quitting", false)
                }
            )
        }
        if (shutdownRequestedRef.compareAndSet(false, true)) {
            val targets = windowsRef.load().values.map { it.target }
            for (t in targets) {
                try {
                    t.requestQuit()
                } catch (_: Throwable) {
                    // Best-effort quit notification.
                }
            }
        }
        return DispatchResult.Ok(
            jsonObject {
                put("ok", true)
                put("quitting", true)
            }
        )
    }

    private sealed class WindowLookup {
        data class Found(val record: WindowRecord) : WindowLookup()
        data class Error(val err: DispatchResult.Err) : WindowLookup()
    }

    private fun resolveWindowOrError(params: JsonValue.JsonObject): WindowLookup {
        val requestedKey: String? = if (hasNonNullField(params, "window")) {
            val s = params.entries["window"]?.asStringOrNull()
            if (s.isNullOrEmpty()) {
                return WindowLookup.Error(
                    DispatchResult.Err(ERR_INVALID_PARAMS, "request 'window' must be a non-empty string")
                )
            }
            s
        } else {
            null
        }
        val map = windowsRef.load()
        val rec = if (requestedKey == null) map.values.firstOrNull() else map[requestedKey]
        if (rec == null) {
            val message = if (requestedKey != null) {
                "window '$requestedKey' not found"
            } else {
                "no open windows registered"
            }
            return WindowLookup.Error(DispatchResult.Err(ERR_WINDOW, message))
        }
        return WindowLookup.Found(rec)
    }

    private fun bumpRevision(windowKey: String): Long? {
        var newRev: Long? = null
        updateWindows { current ->
            val prev = current[windowKey] ?: run {
                newRev = null
                return@updateWindows current
            }
            val nextRev = prev.revision + 1L
            newRev = nextRev
            val updated = LinkedHashMap<String, WindowRecord>(current.size)
            updated.putAll(current)
            updated[windowKey] = prev.copy(revision = nextRev)
            updated
        }
        return newRev
    }

    private fun commitTreeSnapshot(windowKey: String, snapshot: SemanticsTreeSnapshot): Long? {
        var newRev: Long? = null
        updateWindows { current ->
            val prev = current[windowKey] ?: run {
                newRev = null
                return@updateWindows current
            }
            val nextRev = prev.revision + 1L
            newRev = nextRev
            val updated = LinkedHashMap<String, WindowRecord>(current.size)
            updated.putAll(current)
            updated[windowKey] = prev.copy(revision = nextRev, lastTree = snapshot)
            updated
        }
        return newRev
    }

    private fun swapTreeSnapshot(
        windowKey: String,
        snapshot: SemanticsTreeSnapshot,
    ): Pair<SemanticsTreeSnapshot?, Long>? {
        var result: Pair<SemanticsTreeSnapshot?, Long>? = null
        updateWindows { current ->
            val prev = current[windowKey] ?: run {
                result = null
                return@updateWindows current
            }
            val nextRev = prev.revision + 1L
            result = prev.lastTree to nextRev
            val updated = LinkedHashMap<String, WindowRecord>(current.size)
            updated.putAll(current)
            updated[windowKey] = prev.copy(revision = nextRev, lastTree = snapshot)
            updated
        }
        return result
    }

    private fun setVirtualClockState(windowKey: String, virtualEnabled: Boolean) {
        updateWindows { current ->
            val prev = current[windowKey] ?: return@updateWindows current
            val updated = LinkedHashMap<String, WindowRecord>(current.size)
            updated.putAll(current)
            updated[windowKey] = prev.copy(virtualClock = virtualEnabled)
            updated
        }
    }

    private inline fun updateWindows(transform: (Map<String, WindowRecord>) -> Map<String, WindowRecord>) {
        while (true) {
            val current = windowsRef.load()
            val next = transform(current)
            if (next === current || windowsRef.compareAndSet(current, next)) {
                return
            }
        }
    }

    private fun hasNonNullField(params: JsonValue.JsonObject, field: String): Boolean {
        val v = params.entries[field] ?: return false
        return v !is JsonValue.JsonNull
    }

    private fun optionalNonEmptyString(
        params: JsonValue.JsonObject,
        field: String,
    ): String? {
        val v = params.entries[field] ?: return null
        if (v is JsonValue.JsonNull) return null
        return v.asStringOrNull()?.takeIf { it.isNotEmpty() }
    }
}

private const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

/** Pure-Kotlin RFC 4648 base64 encoder used for inline PNG responses. */
internal fun encodeBase64(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    val outLen = ((bytes.size + 2) / 3) * 4
    val sb = StringBuilder(outLen)
    var i = 0
    while (i < bytes.size) {
        val b0 = bytes[i].toInt() and 0xFF
        val hasB1 = i + 1 < bytes.size
        val hasB2 = i + 2 < bytes.size
        val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
        val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0
        val triple = (b0 shl 16) or (b1 shl 8) or b2

        sb.append(BASE64_ALPHABET[(triple ushr 18) and 0x3F])
        sb.append(BASE64_ALPHABET[(triple ushr 12) and 0x3F])
        sb.append(if (hasB1) BASE64_ALPHABET[(triple ushr 6) and 0x3F] else '=')
        sb.append(if (hasB2) BASE64_ALPHABET[triple and 0x3F] else '=')
        i += 3
    }
    return sb.toString()
}
