package org.jetbrains.compose.snapshot

import kotlin.math.ceil

/** Pointer button kinds supported by scripted input replay. */
enum class PointerButtonKind {
    Primary,
    Secondary,
    Middle,
    Back,
    Forward,
}

/** Keyboard modifier flags carried by scripted key events. */
data class KeyModifiers(
    val ctrl: Boolean = false,
    val shift: Boolean = false,
    val alt: Boolean = false,
    val meta: Boolean = false,
    val cmd: Boolean = false,
)

/** Spatial target for pointer events inside a snapshot script. */
sealed class ScriptTarget {
    /** Center of the semantics node matching [key] (`testTag`, `path`, or label). */
    data class ByKey(val key: String) : ScriptTarget()

    /** Absolute coordinates in logical dp relative to the viewport origin. */
    data class ByPointDp(val x: Float, val y: Float) : ScriptTarget()

    /** Offset in logical dp relative to the gesture start / current pointer position. */
    data class RelativeDp(val dx: Float, val dy: Float) : ScriptTarget()
}

/** Deterministic timestamped event executed during `--script` replay or live inspection. */
sealed class ScriptEvent {
    abstract val timeSeconds: Double

    /**
     * Moves the pointer to [target]. For eased drag-to-key steps, [towardFraction] carries the
     * smoothstep interpolation factor in `(0, 1]` from the drag start position to [target].
     */
    data class Move(
        override val timeSeconds: Double,
        val target: ScriptTarget,
        val towardFraction: Float = 1f,
    ) : ScriptEvent()

    data class PointerDown(
        override val timeSeconds: Double,
        val target: ScriptTarget,
        val button: PointerButtonKind = PointerButtonKind.Primary,
    ) : ScriptEvent()

    data class PointerUp(
        override val timeSeconds: Double,
        val target: ScriptTarget,
        val button: PointerButtonKind = PointerButtonKind.Primary,
    ) : ScriptEvent()

    data class Scroll(
        override val timeSeconds: Double,
        val target: ScriptTarget,
        val deltaX: Float,
        val deltaY: Float,
    ) : ScriptEvent()

    data class KeyDown(
        override val timeSeconds: Double,
        val keyName: String,
        val modifiers: KeyModifiers = KeyModifiers(),
        val repeat: Boolean = false,
    ) : ScriptEvent()

    data class KeyUp(
        override val timeSeconds: Double,
        val keyName: String,
        val modifiers: KeyModifiers = KeyModifiers(),
    ) : ScriptEvent()

    data class TextInput(
        override val timeSeconds: Double,
        val text: String,
    ) : ScriptEvent()

    data class FocusKey(
        override val timeSeconds: Double,
        val key: String,
    ) : ScriptEvent()

    data class AwaitKey(
        override val timeSeconds: Double,
        val key: String,
        val waitSeconds: Double,
    ) : ScriptEvent()

    data class Resize(
        override val timeSeconds: Double,
        val widthDp: Float,
        val heightDp: Float,
    ) : ScriptEvent()

    data class SetDevice(
        override val timeSeconds: Double,
        val deviceSpec: String,
    ) : ScriptEvent()

    data class SetTheme(
        override val timeSeconds: Double,
        val themeName: String,
    ) : ScriptEvent()

    data class SetPreferences(
        override val timeSeconds: Double,
        val preferences: AccessibilityPreferences,
    ) : ScriptEvent()

    data class SetTextScale(
        override val timeSeconds: Double,
        val fontScale: Float,
    ) : ScriptEvent()

    data class SetSafeArea(
        override val timeSeconds: Double,
        val safeArea: SnapshotInsetsDp,
    ) : ScriptEvent()

    data class SetKeyboardInset(
        override val timeSeconds: Double,
        val insetDp: Float,
    ) : ScriptEvent()

    data class SnapNow(
        override val timeSeconds: Double,
        val outPath: String,
        val crop: CropSpec? = null,
    ) : ScriptEvent()

    data class TreeNow(
        override val timeSeconds: Double,
        val outPath: String,
    ) : ScriptEvent()

    data class SemanticActionEvent(
        override val timeSeconds: Double,
        val key: String,
        val action: String,
        val text: String? = null,
    ) : ScriptEvent()

    /**
     * Symbolic named timestamp recorded on the virtual timeline so `--at`, `--start`, and
     * `--tree-at` can reference `"name"`, `"name+0.12"`, or `"name-0.05"` (even after `await_key`).
     */
    data class Mark(
        override val timeSeconds: Double,
        val name: String,
    ) : ScriptEvent()
}

/**
 * Parses and expands Rune-style deterministic input scripts with upfront event-budget checking
 * before allocating expanded gesture or typing steps.
 */
object SnapshotScriptParser {
    const val MAX_SCRIPT_SECONDS: Double = 86_400.0
    const val MAX_GESTURE_SECONDS: Double = 600.0
    const val MAX_GESTURE_STEPS: Int = 72_000
    const val DEFAULT_MAX_EVENTS: Int = 8_192

    /**
     * Parses script JSON (either a top-level array `[ ... ]` or `{"events": [ ... ]}`) and
     * expands high-level gestures into stably time-ordered [ScriptEvent]s.
     *
     * @throws IllegalArgumentException on malformed JSON, invalid values, or budget overflow.
     */
    fun parse(jsonText: String, maxEvents: Int = DEFAULT_MAX_EVENTS): List<ScriptEvent> {
        require(maxEvents >= 1) { "maxEvents must be >= 1, got $maxEvents" }
        val root = JsonParser.parse(jsonText)
        return parseValue(root, maxEvents)
    }

    /** Parses an already-decoded [JsonValue] script document. */
    fun parseValue(root: JsonValue, maxEvents: Int = DEFAULT_MAX_EVENTS): List<ScriptEvent> {
        require(maxEvents >= 1) { "maxEvents must be >= 1, got $maxEvents" }
        val items = when (root) {
            is JsonValue.JsonArray -> root.items
            is JsonValue.JsonObject -> {
                val eventsVal = root["events"]
                    ?: throw IllegalArgumentException("Script object must contain an 'events' array")
                eventsVal.asArrayOrNull()?.items
                    ?: throw IllegalArgumentException("Script 'events' field must be an array")
            }
            else -> throw IllegalArgumentException("Script must be a JSON array or {\"events\": [...]}")
        }
        if (items.size > maxEvents) {
            throw IllegalArgumentException(
                "Script has ${items.size} entries, exceeding the $maxEvents-event limit"
            )
        }

        val out = ArrayList<ScriptEvent>()
        val seenMarks = LinkedHashSet<String>()
        for ((idx, item) in items.withIndex()) {
            val obj = item.asObjectOrNull()
                ?: throw IllegalArgumentException("Script event #$idx must be a JSON object")
            checkBudget(out.size, 0, maxEvents)
            val t = parseEventTime(idx, obj)
            parseSingleEvent(idx, obj, t, maxEvents, out, seenMarks)
        }
        checkBudget(out.size, 0, maxEvents)
        // Kotlin's sortedBy is stable; all timestamps are validated finite in [0, MAX_SCRIPT_SECONDS].
        return out.sortedBy { it.timeSeconds }
    }

    private fun parseSingleEvent(
        idx: Int,
        obj: JsonValue.JsonObject,
        t: Double,
        maxEvents: Int,
        out: MutableList<ScriptEvent>,
        seenMarks: MutableSet<String>,
    ) {
        val rawType = optField(obj, "type")?.asStringOrNull()
        if (optField(obj, "type") != null && rawType == null) {
            throw eventErr(idx, "'type' must be a string")
        }

        // Shorthand Rune-style top-level keys when "type" is omitted.
        if (rawType == null) {
            if (optField(obj, "focus_key") != null) {
                validateAllowedKeys(idx, obj, "focus_key", SHORTHAND_FOCUS_KEYS)
                emitFocusKey(idx, obj, t, maxEvents, out)
                return
            }
            if (optField(obj, "device") != null) {
                validateAllowedKeys(idx, obj, "device", SHORTHAND_DEVICE_KEYS)
                emitDevice(idx, obj, t, maxEvents, out)
                return
            }
            if (optField(obj, "theme") != null) {
                validateAllowedKeys(idx, obj, "theme", SHORTHAND_THEME_KEYS)
                emitTheme(idx, obj, t, maxEvents, out)
                return
            }
            if (optField(obj, "prefer") != null || optField(obj, "text_scale") != null || optField(obj, "textScale") != null) {
                validateAllowedKeys(idx, obj, "prefer/text_scale", SHORTHAND_PREFER_KEYS)
                if (optField(obj, "text_scale") != null && optField(obj, "textScale") != null) {
                    throw eventErr(idx, "conflicting duplicate alias fields 'text_scale' and 'textScale'")
                }
                if (optField(obj, "prefer") != null) {
                    val prefs = parsePreferValue(optField(obj, "prefer")!!, "script event #$idx 'prefer'")
                    checkBudget(out.size, 1, maxEvents)
                    out.add(ScriptEvent.SetPreferences(t, prefs))
                }
                val ts = optField(obj, "text_scale") ?: optField(obj, "textScale")
                if (ts != null) {
                    val scale = parseTextScale(idx, ts)
                    checkBudget(out.size, 1, maxEvents)
                    out.add(ScriptEvent.SetTextScale(t, scale))
                }
                return
            }
            val saKeys = listOf("safe_area", "safeArea").filter { optField(obj, it) != null }
            if (saKeys.isNotEmpty()) {
                validateAllowedKeys(idx, obj, "safe_area", SHORTHAND_SAFE_AREA_KEYS)
                if (saKeys.size > 1) {
                    throw eventErr(idx, "conflicting duplicate alias fields ${saKeys.joinToString { "'$it'" }}")
                }
                val insets = parseSafeAreaValue(optField(obj, saKeys[0])!!, "script event #$idx 'safe_area'")
                checkBudget(out.size, 1, maxEvents)
                out.add(ScriptEvent.SetSafeArea(t, insets))
                return
            }
            val kbKeys = listOf("keyboard_inset", "keyboardInset", "keyboard_inset_dp", "keyboardInsetDp")
                .filter { optField(obj, it) != null }
            if (kbKeys.isNotEmpty()) {
                validateAllowedKeys(idx, obj, "keyboard_inset", SHORTHAND_KEYBOARD_KEYS)
                if (kbKeys.size > 1) {
                    throw eventErr(idx, "conflicting duplicate alias fields ${kbKeys.joinToString { "'$it'" }}")
                }
                val inset = parseNonNegativeFloat(idx, kbKeys[0], optField(obj, kbKeys[0])!!, max = 4096f)
                checkBudget(out.size, 1, maxEvents)
                out.add(ScriptEvent.SetKeyboardInset(t, inset))
                return
            }
            if (optField(obj, "snap") != null) {
                validateAllowedKeys(idx, obj, "snap", SHORTHAND_SNAP_KEYS)
                emitSnap(idx, obj, t, maxEvents, out)
                return
            }
            if (optField(obj, "tree") != null) {
                validateAllowedKeys(idx, obj, "tree", SHORTHAND_TREE_KEYS)
                emitTree(idx, obj, t, maxEvents, out)
                return
            }
            if (optField(obj, "mark") != null) {
                validateAllowedKeys(idx, obj, "mark", SHORTHAND_MARK_KEYS)
                emitMark(idx, obj, t, maxEvents, out, seenMarks)
                return
            }
            if (optField(obj, "await_key") != null) {
                validateAllowedKeys(idx, obj, "await_key", SHORTHAND_AWAIT_KEY_KEYS)
                emitStandaloneAwaitKey(idx, obj, t, maxEvents, out)
                return
            }
            if (optField(obj, "action") != null) {
                validateAllowedKeys(idx, obj, "action", SHORTHAND_ACTION_KEYS)
                emitAction(idx, obj, t, maxEvents, out)
                return
            }
            validateAllowedKeys(idx, obj, "tap", SHORTHAND_TAP_KEYS)
        }

        val type = (rawType ?: "tap").lowercase().replace('_', '-')
        when (type) {
            "mark" -> emitMark(idx, obj, t, maxEvents, out, seenMarks)
            "await-key" -> emitStandaloneAwaitKey(idx, obj, t, maxEvents, out)
            "focus-key" -> emitFocusKey(idx, obj, t, maxEvents, out)
            "device" -> emitDevice(idx, obj, t, maxEvents, out)
            "theme" -> emitTheme(idx, obj, t, maxEvents, out)
            "prefer" -> {
                val prefVal = optField(obj, "prefer") ?: optField(obj, "value")
                    ?: throw eventErr(idx, "'prefer' event requires a 'prefer' or 'value' field")
                val prefs = parsePreferValue(prefVal, "script event #$idx 'prefer'")
                checkBudget(out.size, 1, maxEvents)
                out.add(ScriptEvent.SetPreferences(t, prefs))
            }
            "text-scale" -> {
                val tsVal = optField(obj, "text_scale") ?: optField(obj, "textScale") ?: optField(obj, "value")
                    ?: throw eventErr(idx, "'text_scale' event requires a numeric value")
                val scale = parseTextScale(idx, tsVal)
                checkBudget(out.size, 1, maxEvents)
                out.add(ScriptEvent.SetTextScale(t, scale))
            }
            "safe-area" -> {
                val saVal = optField(obj, "safe_area") ?: optField(obj, "safeArea") ?: optField(obj, "value")
                    ?: throw eventErr(idx, "'safe_area' event requires insets")
                val insets = parseSafeAreaValue(saVal, "script event #$idx 'safe_area'")
                checkBudget(out.size, 1, maxEvents)
                out.add(ScriptEvent.SetSafeArea(t, insets))
            }
            "keyboard-inset" -> {
                val kbVal = optField(obj, "keyboard_inset")
                    ?: optField(obj, "keyboardInset")
                    ?: optField(obj, "keyboard_inset_dp")
                    ?: optField(obj, "keyboardInsetDp")
                    ?: optField(obj, "inset")
                    ?: optField(obj, "value")
                    ?: throw eventErr(idx, "'keyboard_inset' event requires a numeric value")
                val inset = parseNonNegativeFloat(idx, "keyboard_inset", kbVal, max = 4096f)
                checkBudget(out.size, 1, maxEvents)
                out.add(ScriptEvent.SetKeyboardInset(t, inset))
            }
            "resize" -> {
                val wVal = optField(obj, "width") ?: optField(obj, "w") ?: optField(obj, "widthDp")
                val hVal = optField(obj, "height") ?: optField(obj, "h") ?: optField(obj, "heightDp")
                if (wVal == null || hVal == null) {
                    throw eventErr(idx, "'resize' event requires 'width' and 'height' in dp")
                }
                val w = parsePositiveFloat(idx, "width", wVal, max = 16_384f)
                val h = parsePositiveFloat(idx, "height", hVal, max = 16_384f)
                checkBudget(out.size, 1, maxEvents)
                out.add(ScriptEvent.Resize(t, w, h))
            }
            "snap" -> emitSnap(idx, obj, t, maxEvents, out)
            "tree" -> emitTree(idx, obj, t, maxEvents, out)
            "action" -> emitAction(idx, obj, t, maxEvents, out)
            "move" -> {
                val pos = parseTarget(idx, obj)
                emitOptionalAwait(idx, obj, t, pos, maxEvents, out)
                checkBudget(out.size, 1, maxEvents)
                out.add(ScriptEvent.Move(t, pos))
            }
            "down" -> {
                val pos = parseTarget(idx, obj)
                val button = parseButton(idx, obj)
                emitOptionalAwait(idx, obj, t, pos, maxEvents, out)
                checkBudget(out.size, 2, maxEvents)
                out.add(ScriptEvent.Move(t, pos))
                out.add(ScriptEvent.PointerDown(t, pos, button))
            }
            "up" -> {
                val pos = parseTarget(idx, obj)
                val button = parseButton(idx, obj)
                checkBudget(out.size, 1, maxEvents)
                out.add(ScriptEvent.PointerUp(t, pos, button))
            }
            "secondary-down" -> {
                val pos = parseTarget(idx, obj)
                emitOptionalAwait(idx, obj, t, pos, maxEvents, out)
                checkBudget(out.size, 2, maxEvents)
                out.add(ScriptEvent.Move(t, pos))
                out.add(ScriptEvent.PointerDown(t, pos, PointerButtonKind.Secondary))
            }
            "secondary-up" -> {
                val pos = parseTarget(idx, obj)
                checkBudget(out.size, 1, maxEvents)
                out.add(ScriptEvent.PointerUp(t, pos, PointerButtonKind.Secondary))
            }
            "secondary-click" -> {
                val pos = parseTarget(idx, obj)
                val hold = parseSeconds(idx, obj, "hold", 0.08)
                val upT = validateEventTime(idx, t + hold, "secondary-click pointer up")
                emitOptionalAwait(idx, obj, t, pos, maxEvents, out)
                checkBudget(out.size, 3, maxEvents)
                out.add(ScriptEvent.Move(t, pos))
                out.add(ScriptEvent.PointerDown(t, pos, PointerButtonKind.Secondary))
                out.add(ScriptEvent.PointerUp(upT, pos, PointerButtonKind.Secondary))
            }
            "tap", "click" -> {
                val pos = parseTarget(idx, obj)
                val button = parseButton(idx, obj)
                val hold = parseSeconds(idx, obj, "hold", 0.08)
                val upT = validateEventTime(idx, t + hold, "$type pointer up")
                emitOptionalAwait(idx, obj, t, pos, maxEvents, out)
                checkBudget(out.size, 3, maxEvents)
                out.add(ScriptEvent.Move(t, pos))
                out.add(ScriptEvent.PointerDown(t, pos, button))
                out.add(ScriptEvent.PointerUp(upT, ScriptTarget.RelativeDp(0f, 0f), button))
            }
            "double-click", "double-tap", "triple-click" -> {
                val pos = parseTarget(idx, obj)
                val button = parseButton(idx, obj)
                val hold = parseSeconds(idx, obj, "hold", 0.06)
                val gap = maxOf(parseSeconds(idx, obj, "gap", 0.15), hold + 0.01)
                val presses = if (type == "triple-click") 3 else 2
                emitOptionalAwait(idx, obj, t, pos, maxEvents, out)
                checkBudget(out.size, presses * 3, maxEvents)
                for (k in 0 until presses) {
                    val start = validateEventTime(idx, t + gap * k.toDouble(), "$type press #$k start")
                    val upT = validateEventTime(idx, start + hold, "$type press #$k pointer up")
                    out.add(ScriptEvent.Move(start, pos))
                    out.add(ScriptEvent.PointerDown(start, pos, button))
                    out.add(ScriptEvent.PointerUp(upT, ScriptTarget.RelativeDp(0f, 0f), button))
                }
            }
            "drag" -> {
                val pos = parseTarget(idx, obj)
                val button = parseButton(idx, obj)
                val (dur, steps) = parseGestureSteps(idx, obj, defaultDur = 0.3, gesture = "drag")
                val endT = validateEventTime(idx, t + dur + 0.02, "drag pointer up")
                val toVal = optField(obj, "to")
                val hasDx = optField(obj, "dx") != null
                val hasDy = optField(obj, "dy") != null
                val toKey = if (toVal != null) {
                    if (hasDx || hasDy) {
                        throw eventErr(idx, "'drag' takes either 'to' or 'dx'/'dy', not both")
                    }
                    toVal.asStringOrNull()?.takeIf { it.isNotBlank() }
                        ?: throw eventErr(idx, "'drag' field 'to' must be a non-empty element key")
                } else {
                    null
                }
                val dx = if (hasDx) parseFiniteFloat(idx, "dx", optField(obj, "dx")!!) else 0f
                val dy = if (hasDy) parseFiniteFloat(idx, "dy", optField(obj, "dy")!!) else 0f
                emitOptionalAwait(idx, obj, t, pos, maxEvents, out)
                checkBudget(out.size, steps + 3, maxEvents)
                out.add(ScriptEvent.Move(t, pos))
                out.add(ScriptEvent.PointerDown(t, pos, button))
                for (s in 1..steps) {
                    val lin = s.toFloat() / steps.toFloat()
                    val eased = lin * lin * (3f - 2f * lin)
                    val stepT = validateEventTime(idx, t + dur * s.toDouble() / steps.toDouble(), "drag step")
                    val stepEvent = if (toKey != null) {
                        ScriptEvent.Move(
                            timeSeconds = stepT,
                            target = ScriptTarget.ByKey(toKey),
                            towardFraction = eased,
                        )
                    } else {
                        ScriptEvent.Move(
                            timeSeconds = stepT,
                            target = ScriptTarget.RelativeDp(dx * eased, dy * eased),
                        )
                    }
                    out.add(stepEvent)
                }
                val endTarget = if (toKey != null) ScriptTarget.ByKey(toKey) else ScriptTarget.RelativeDp(dx, dy)
                out.add(ScriptEvent.PointerUp(endT, endTarget, button))
            }
            "scroll", "wheel" -> {
                val pos = parseTarget(idx, obj)
                val dx = optField(obj, "dx")?.let { parseFiniteFloat(idx, "dx", it) } ?: 0f
                val dy = optField(obj, "dy")?.let { parseFiniteFloat(idx, "dy", it) } ?: 0f
                val hasDur = optField(obj, "dur") != null
                val hasSteps = optField(obj, "steps") != null
                emitOptionalAwait(idx, obj, t, pos, maxEvents, out)
                if (type == "wheel" && !hasDur && !hasSteps) {
                    val add = if (pos is ScriptTarget.RelativeDp) 1 else 2
                    checkBudget(out.size, add, maxEvents)
                    if (pos !is ScriptTarget.RelativeDp) out.add(ScriptEvent.Move(t, pos))
                    out.add(ScriptEvent.Scroll(t, pos, dx, dy))
                } else if (hasDur || hasSteps || type == "scroll") {
                    val defaultDur = if (type == "scroll") 0.2 else 0.0
                    val durRaw = optField(obj, "dur")?.asDoubleOrNull() ?: defaultDur
                    if (durRaw == 0.0 && !hasSteps) {
                        val add = if (pos is ScriptTarget.RelativeDp) 1 else 2
                        checkBudget(out.size, add, maxEvents)
                        if (pos !is ScriptTarget.RelativeDp) out.add(ScriptEvent.Move(t, pos))
                        out.add(ScriptEvent.Scroll(t, pos, dx, dy))
                    } else {
                        val (dur, steps) = parseGestureSteps(idx, obj, defaultDur = 0.2, gesture = type)
                        validateEventTime(idx, t + dur, "$type end")
                        checkBudget(out.size, steps + 1, maxEvents)
                        out.add(ScriptEvent.Move(t, pos))
                        var prevX = 0f
                        var prevY = 0f
                        for (s in 1..steps) {
                            val lin = s.toFloat() / steps.toFloat()
                            // Quadratic ease-out matching Rune's eased scroll swipe.
                            val eased = lin * (2f - lin)
                            val curX = dx * eased
                            val curY = dy * eased
                            out.add(
                                ScriptEvent.Scroll(
                                    timeSeconds = t + dur * s.toDouble() / steps.toDouble(),
                                    target = pos,
                                    deltaX = curX - prevX,
                                    deltaY = curY - prevY,
                                )
                            )
                            prevX = curX
                            prevY = curY
                        }
                    }
                }
            }
            "type" -> {
                val textVal = optField(obj, "text")
                val text = textVal?.asStringOrNull()
                    ?: throw eventErr(idx, "'type' event requires a 'text' string")
                val every = parseSeconds(idx, obj, "every", 0.035)
                val scalarCount = countUnicodeScalars(text)
                checkBudget(out.size, scalarCount, maxEvents)
                if (scalarCount > 0) {
                    validateEventTime(idx, t + every * (scalarCount - 1).toDouble(), "type end")
                }
                val chars = splitUnicodeGlyphs(text)
                for (k in chars.indices) {
                    out.add(ScriptEvent.TextInput(t + every * k.toDouble(), chars[k]))
                }
            }
            "key", "key-up" -> {
                val name = optField(obj, "name")?.asStringOrNull()
                    ?: optField(obj, "key")?.asStringOrNull()
                    ?: throw eventErr(idx, "'$type' event requires a 'name' string")
                if (name.isEmpty()) throw eventErr(idx, "'$type' key name must not be empty")
                val mods = parseModifiers(idx, obj)
                checkBudget(out.size, 1, maxEvents)
                if (type == "key-up") {
                    out.add(ScriptEvent.KeyUp(t, name, mods))
                } else {
                    val repeat = optField(obj, "repeat")?.asBoolOrNull() ?: false
                    out.add(ScriptEvent.KeyDown(t, name, mods, repeat))
                }
            }
            else -> throw eventErr(idx, "unknown event type '$rawType'")
        }
    }

    private fun emitFocusKey(
        idx: Int,
        obj: JsonValue.JsonObject,
        t: Double,
        maxEvents: Int,
        out: MutableList<ScriptEvent>,
    ) {
        val raw = optField(obj, "focus_key") ?: optField(obj, "key")
        val key = raw?.asStringOrNull()?.takeIf { it.isNotEmpty() }
            ?: throw eventErr(idx, "'focus_key' must be a non-empty string")
        val waitS = parseOptionalWaitS(idx, obj)
        val needed = if (waitS != null) 2 else 1
        checkBudget(out.size, needed, maxEvents)
        if (waitS != null) {
            out.add(ScriptEvent.AwaitKey(t, key, waitS))
        }
        out.add(ScriptEvent.FocusKey(t, key))
    }

    private fun emitDevice(
        idx: Int,
        obj: JsonValue.JsonObject,
        t: Double,
        maxEvents: Int,
        out: MutableList<ScriptEvent>,
    ) {
        val spec = (optField(obj, "device") ?: optField(obj, "value"))?.asStringOrNull()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw eventErr(idx, "'device' event requires a non-empty device preset or WxH[@scale] string")
        checkBudget(out.size, 1, maxEvents)
        out.add(ScriptEvent.SetDevice(t, spec))
    }

    private fun emitTheme(
        idx: Int,
        obj: JsonValue.JsonObject,
        t: Double,
        maxEvents: Int,
        out: MutableList<ScriptEvent>,
    ) {
        val theme = (optField(obj, "theme") ?: optField(obj, "value"))?.asStringOrNull()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw eventErr(idx, "'theme' event requires a non-empty theme name")
        checkBudget(out.size, 1, maxEvents)
        out.add(ScriptEvent.SetTheme(t, theme))
    }

    private fun emitSnap(
        idx: Int,
        obj: JsonValue.JsonObject,
        t: Double,
        maxEvents: Int,
        out: MutableList<ScriptEvent>,
    ) {
        val path = (optField(obj, "snap") ?: optField(obj, "out"))?.asStringOrNull()
            ?.takeIf { it.isNotBlank() && it.indexOf('\u0000') < 0 }
            ?: throw eventErr(idx, "'snap' event requires a non-empty 'out' or 'snap' path")
        val crop = optField(obj, "crop")?.let { parseCropValue(it, "script event #$idx 'crop'") }
        checkBudget(out.size, 1, maxEvents)
        out.add(ScriptEvent.SnapNow(t, path, crop))
    }

    private fun emitTree(
        idx: Int,
        obj: JsonValue.JsonObject,
        t: Double,
        maxEvents: Int,
        out: MutableList<ScriptEvent>,
    ) {
        val path = (optField(obj, "tree") ?: optField(obj, "out"))?.asStringOrNull()
            ?.takeIf { it.isNotBlank() && it.indexOf('\u0000') < 0 }
            ?: throw eventErr(idx, "'tree' event requires a non-empty 'out' or 'tree' path")
        checkBudget(out.size, 1, maxEvents)
        out.add(ScriptEvent.TreeNow(t, path))
    }

    private fun emitAction(
        idx: Int,
        obj: JsonValue.JsonObject,
        t: Double,
        maxEvents: Int,
        out: MutableList<ScriptEvent>,
    ) {
        val key = optField(obj, "key")?.asStringOrNull()?.takeIf { it.isNotEmpty() }
            ?: throw eventErr(idx, "'action' event requires a non-empty 'key'")
        val action = optField(obj, "action")?.asStringOrNull()?.takeIf { it.isNotEmpty() }
            ?: throw eventErr(idx, "'action' event requires a non-empty 'action' name")
        val text = optField(obj, "text")?.let {
            it.asStringOrNull() ?: throw eventErr(idx, "'action' field 'text' must be a string")
        }
        checkBudget(out.size, 1, maxEvents)
        out.add(ScriptEvent.SemanticActionEvent(t, key, action, text))
    }

    private fun emitOptionalAwait(
        idx: Int,
        obj: JsonValue.JsonObject,
        t: Double,
        pos: ScriptTarget,
        maxEvents: Int,
        out: MutableList<ScriptEvent>,
    ) {
        val waitS = parseOptionalWaitS(idx, obj) ?: return
        if (pos is ScriptTarget.ByKey) {
            checkBudget(out.size, 1, maxEvents)
            out.add(ScriptEvent.AwaitKey(t, pos.key, waitS))
        }
    }

    private fun parseEventTime(idx: Int, obj: JsonValue.JsonObject): Double {
        val raw = optField(obj, "t") ?: return 0.0
        val t = raw.asDoubleOrNull()
            ?: throw eventErr(idx, "'t' must be a finite number between 0 and $MAX_SCRIPT_SECONDS")
        if (!t.isFinite() || t < 0.0 || t > MAX_SCRIPT_SECONDS) {
            throw eventErr(idx, "'t' must be between 0 and $MAX_SCRIPT_SECONDS seconds: $t")
        }
        return t
    }

    private fun parseTarget(idx: Int, obj: JsonValue.JsonObject): ScriptTarget {
        optField(obj, "key")?.let { v ->
            val key = v.asStringOrNull()?.takeIf { it.isNotEmpty() }
                ?: throw eventErr(idx, "'key' must be a non-empty string")
            return ScriptTarget.ByKey(key)
        }
        optField(obj, "at")?.let { v ->
            val arr = v.asArrayOrNull()
            if (arr != null && arr.items.size == 2) {
                val x = parseFiniteFloat(idx, "at[0]", arr.items[0])
                val y = parseFiniteFloat(idx, "at[1]", arr.items[1])
                return ScriptTarget.ByPointDp(x, y)
            }
            throw eventErr(idx, "'at' must be a 2-element [x, y] numeric array")
        }
        val xVal = optField(obj, "x")
        val yVal = optField(obj, "y")
        if (xVal != null && yVal != null) {
            return ScriptTarget.ByPointDp(
                parseFiniteFloat(idx, "x", xVal),
                parseFiniteFloat(idx, "y", yVal),
            )
        }
        if (xVal != null || yVal != null) {
            throw eventErr(idx, "both 'x' and 'y' must be provided together")
        }
        return ScriptTarget.RelativeDp(0f, 0f)
    }

    private fun parseButton(idx: Int, obj: JsonValue.JsonObject): PointerButtonKind {
        val raw = optField(obj, "button") ?: return PointerButtonKind.Primary
        val name = raw.asStringOrNull()?.lowercase()
            ?: throw eventErr(idx, "'button' must be a string")
        return when (name) {
            "primary", "left" -> PointerButtonKind.Primary
            "secondary", "right" -> PointerButtonKind.Secondary
            "middle" -> PointerButtonKind.Middle
            "back" -> PointerButtonKind.Back
            "forward" -> PointerButtonKind.Forward
            else -> throw eventErr(idx, "unknown button '$name'")
        }
    }

    private fun parseModifiers(idx: Int, obj: JsonValue.JsonObject): KeyModifiers {
        fun flag(name: String): Boolean {
            val v = optField(obj, name) ?: return false
            return v.asBoolOrNull() ?: throw eventErr(idx, "modifier '$name' must be a boolean")
        }
        var ctrl = flag("ctrl")
        var shift = flag("shift")
        var alt = flag("alt")
        var meta = flag("meta")
        var cmd = flag("cmd")
        optField(obj, "mods")?.let { modsVal ->
            val str = modsVal.asStringOrNull() ?: throw eventErr(idx, "'mods' must be a string like 'ctrl+shift'")
            for (part in str.split('+')) {
                val token = part.trim().lowercase()
                if (token.isEmpty()) continue
                when (token) {
                    "ctrl", "control" -> ctrl = true
                    "shift" -> shift = true
                    "alt", "option" -> alt = true
                    "meta", "super", "logo", "win" -> meta = true
                    "cmd", "command" -> cmd = true
                    else -> throw eventErr(idx, "unknown modifier '$part' in 'mods'")
                }
            }
        }
        return KeyModifiers(ctrl = ctrl, shift = shift, alt = alt, meta = meta, cmd = cmd)
    }

    private fun parseGestureSteps(
        idx: Int,
        obj: JsonValue.JsonObject,
        defaultDur: Double,
        gesture: String,
    ): Pair<Double, Int> {
        val rawDur = optField(obj, "dur")?.let {
            it.asDoubleOrNull() ?: throw eventErr(idx, "$gesture 'dur' must be a finite number")
        } ?: defaultDur
        if (!rawDur.isFinite() || rawDur < 0.0 || rawDur > MAX_GESTURE_SECONDS) {
            throw eventErr(idx, "$gesture 'dur' must be between 0 and $MAX_GESTURE_SECONDS seconds: $rawDur")
        }
        val dur = maxOf(rawDur, 0.01)
        val explicitSteps = optField(obj, "steps")?.let {
            val s = it.asIntOrNull() ?: throw eventErr(idx, "$gesture 'steps' must be an integer")
            if (s < 1 || s > MAX_GESTURE_STEPS) {
                throw eventErr(idx, "$gesture 'steps' must be in [1, $MAX_GESTURE_STEPS], got $s")
            }
            s
        }
        val steps = explicitSteps ?: ceil(dur * 120.0).toInt().coerceIn(1, MAX_GESTURE_STEPS)
        return dur to steps
    }

    private fun parseSeconds(idx: Int, obj: JsonValue.JsonObject, field: String, default: Double): Double {
        val raw = optField(obj, field) ?: return default
        val secs = raw.asDoubleOrNull()
            ?: throw eventErr(idx, "'$field' must be a finite number between 0 and $MAX_SCRIPT_SECONDS")
        if (!secs.isFinite() || secs < 0.0 || secs > MAX_SCRIPT_SECONDS) {
            throw eventErr(idx, "'$field' must be between 0 and $MAX_SCRIPT_SECONDS seconds: $secs")
        }
        return secs
    }

    private fun parseOptionalWaitS(idx: Int, obj: JsonValue.JsonObject): Double? {
        val raw = optField(obj, "wait_s") ?: return null
        val waitS = raw.asDoubleOrNull()
            ?: throw eventErr(idx, "'wait_s' must be a finite number between 0 and $MAX_SCRIPT_SECONDS")
        if (!waitS.isFinite() || waitS < 0.0 || waitS > MAX_SCRIPT_SECONDS) {
            throw eventErr(idx, "'wait_s' must be between 0 and $MAX_SCRIPT_SECONDS seconds: $waitS")
        }
        return if (waitS > 0.0) waitS else null
    }

    private fun parseTextScale(idx: Int, value: JsonValue): Float {
        val raw = value.asDoubleOrNull()
            ?: throw eventErr(idx, "'text_scale' must be a finite number in [${SnapshotArgs.MIN_TEXT_SCALE}, ${SnapshotArgs.MAX_TEXT_SCALE}]")
        val f = raw.toFloat()
        if (!f.isFinite() || f < SnapshotArgs.MIN_TEXT_SCALE || f > SnapshotArgs.MAX_TEXT_SCALE) {
            throw eventErr(idx, "'text_scale' must be in [${SnapshotArgs.MIN_TEXT_SCALE}, ${SnapshotArgs.MAX_TEXT_SCALE}], got $raw")
        }
        return f
    }

    private fun parseFiniteFloat(idx: Int, field: String, value: JsonValue): Float {
        val d = value.asDoubleOrNull() ?: throw eventErr(idx, "'$field' must be a finite number")
        val f = d.toFloat()
        if (!f.isFinite()) throw eventErr(idx, "'$field' must be finite in Float: $d")
        return f
    }

    private fun parsePositiveFloat(idx: Int, field: String, value: JsonValue, max: Float): Float {
        val f = parseFiniteFloat(idx, field, value)
        if (f <= 0f || f > max) throw eventErr(idx, "'$field' must be in (0, $max], got $f")
        return f
    }

    private fun parseNonNegativeFloat(idx: Int, field: String, value: JsonValue, max: Float): Float {
        val f = parseFiniteFloat(idx, field, value)
        if (f < 0f || f > max) throw eventErr(idx, "'$field' must be in [0, $max], got $f")
        return f
    }

    private fun validateEventTime(idx: Int, time: Double, label: String): Double {
        if (!time.isFinite() || time < 0.0 || time > MAX_SCRIPT_SECONDS) {
            throw eventErr(idx, "$label timestamp ($time s) must be between 0 and $MAX_SCRIPT_SECONDS seconds")
        }
        return time
    }

    private fun validateAllowedKeys(
        idx: Int,
        obj: JsonValue.JsonObject,
        kind: String,
        allowed: Set<String>,
    ) {
        for (key in obj.entries.keys) {
            if (key !in allowed) {
                throw eventErr(idx, "unexpected or conflicting field '$key' in shorthand '$kind' event")
            }
        }
    }

    private fun checkBudget(current: Int, add: Int, maxEvents: Int) {
        val total = current.toLong() + add.toLong()
        if (total > maxEvents.toLong()) {
            throw IllegalArgumentException(
                "Input expanded to $total events, exceeding the $maxEvents-event limit"
            )
        }
    }

    private fun countUnicodeScalars(text: String): Int {
        var count = 0
        var i = 0
        val len = text.length
        while (i < len) {
            val c = text[i]
            if (c.isHighSurrogate() && i + 1 < len && text[i + 1].isLowSurrogate()) {
                i += 2
            } else {
                i++
            }
            count++
        }
        return count
    }

    private fun splitUnicodeGlyphs(text: String): List<String> {
        val result = ArrayList<String>(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
                result.add(text.substring(i, i + 2))
                i += 2
            } else {
                result.add(c.toString())
                i++
            }
        }
        return result
    }

    private fun emitMark(
        idx: Int,
        obj: JsonValue.JsonObject,
        t: Double,
        maxEvents: Int,
        out: MutableList<ScriptEvent>,
        seenMarks: MutableSet<String>,
    ) {
        val markVal = optField(obj, "mark")
        val nameVal = optField(obj, "name")
        if (markVal != null && nameVal != null) {
            throw eventErr(idx, "conflicting duplicate alias fields 'mark' and 'name'")
        }
        val raw = (markVal ?: nameVal)?.asStringOrNull()?.trim()
        if (raw.isNullOrEmpty() || !SnapshotTimeSpec.isValidMarkName(raw)) {
            throw eventErr(
                idx,
                "'mark' name must be a valid identifier ([A-Za-z_][A-Za-z0-9_.]*), got '${raw ?: ""}'"
            )
        }
        if (!seenMarks.add(raw)) {
            throw eventErr(idx, "duplicate script mark '$raw'")
        }
        checkBudget(out.size, 1, maxEvents)
        out.add(ScriptEvent.Mark(t, raw))
    }

    private fun emitStandaloneAwaitKey(
        idx: Int,
        obj: JsonValue.JsonObject,
        t: Double,
        maxEvents: Int,
        out: MutableList<ScriptEvent>,
    ) {
        val awaitVal = optField(obj, "await_key")
        val keyVal = optField(obj, "key")
        if (awaitVal != null && keyVal != null) {
            throw eventErr(idx, "conflicting duplicate alias fields 'await_key' and 'key'")
        }
        val key = (awaitVal ?: keyVal)?.asStringOrNull()?.trim()
        if (key.isNullOrEmpty()) {
            throw eventErr(idx, "'await_key' event requires a non-empty 'key' or 'await_key' string")
        }
        val hasWaitS = optField(obj, "wait_s") != null
        val hasWait = optField(obj, "wait") != null
        if (hasWaitS && hasWait) {
            throw eventErr(idx, "conflicting duplicate alias fields 'wait_s' and 'wait'")
        }
        val wait = when {
            hasWaitS -> parseSeconds(idx, obj, "wait_s", 5.0)
            hasWait -> parseSeconds(idx, obj, "wait", 5.0)
            else -> 5.0
        }
        checkBudget(out.size, 1, maxEvents)
        out.add(ScriptEvent.AwaitKey(t, key, wait))
    }

    private fun eventErr(idx: Int, detail: String): IllegalArgumentException =
        IllegalArgumentException("Script event #$idx: $detail")

    private val SHORTHAND_FOCUS_KEYS = setOf("t", "focus_key", "wait_s")
    private val SHORTHAND_AWAIT_KEY_KEYS = setOf("t", "await_key", "wait", "wait_s")
    private val SHORTHAND_DEVICE_KEYS = setOf("t", "device")
    private val SHORTHAND_THEME_KEYS = setOf("t", "theme")
    private val SHORTHAND_PREFER_KEYS = setOf("t", "prefer", "text_scale", "textScale")
    private val SHORTHAND_SAFE_AREA_KEYS = setOf("t", "safe_area", "safeArea")
    private val SHORTHAND_KEYBOARD_KEYS = setOf("t", "keyboard_inset", "keyboardInset", "keyboard_inset_dp", "keyboardInsetDp")
    private val SHORTHAND_SNAP_KEYS = setOf("t", "snap", "crop")
    private val SHORTHAND_TREE_KEYS = setOf("t", "tree")
    private val SHORTHAND_ACTION_KEYS = setOf("t", "action", "key", "text")
    private val SHORTHAND_MARK_KEYS = setOf("t", "mark")
    private val SHORTHAND_TAP_KEYS = setOf("t", "key", "at", "x", "y", "button", "hold", "wait_s")
}

internal fun optField(obj: JsonValue.JsonObject, key: String): JsonValue? =
    obj.entries[key]?.takeUnless { it is JsonValue.JsonNull }

internal fun parsePreferValue(value: JsonValue, context: String): AccessibilityPreferences {
    return when (value) {
        is JsonValue.JsonString -> SnapshotArgs.parsePrefer(value.value)
        is JsonValue.JsonArray -> {
            var rm = false
            var rt = false
            var ic = false
            for (item in value.items) {
                val s = item.asStringOrNull()
                    ?: throw IllegalArgumentException("$context array entries must be strings")
                if (s.contains(',')) {
                    throw IllegalArgumentException("$context array entries must be single preference names")
                }
                val one = SnapshotArgs.parsePrefer(s)
                rm = rm || one.reduceMotion
                rt = rt || one.reduceTransparency
                ic = ic || one.increaseContrast
            }
            AccessibilityPreferences(reduceMotion = rm, reduceTransparency = rt, increaseContrast = ic)
        }
        is JsonValue.JsonObject -> {
            var rm = false
            var rt = false
            var ic = false
            for ((k, v) in value.entries) {
                val bool = v.asBoolOrNull()
                    ?: throw IllegalArgumentException("$context.$k must be a boolean")
                when (k.lowercase().replace('-', '_')) {
                    "reduce_motion", "reduced_motion" -> rm = bool
                    "reduce_transparency", "reduced_transparency" -> rt = bool
                    "increase_contrast", "increased_contrast" -> ic = bool
                    else -> throw IllegalArgumentException(
                        "Unknown preference key '$k' in $context; expected reduce_motion, reduce_transparency, or increase_contrast"
                    )
                }
            }
            AccessibilityPreferences(reduceMotion = rm, reduceTransparency = rt, increaseContrast = ic)
        }
        else -> throw IllegalArgumentException(
            "$context must be a comma-separated string, array of names, or boolean object"
        )
    }
}

internal fun parseSafeAreaValue(value: JsonValue, context: String): SnapshotInsetsDp {
    return when (value) {
        is JsonValue.JsonString -> SnapshotArgs.parseSafeArea(value.value)
        is JsonValue.JsonArray -> {
            val nums = value.items.map { item ->
                val v = item.asDoubleOrNull()?.toFloat()
                    ?: throw IllegalArgumentException("$context array entries must be finite numbers")
                if (!v.isFinite() || v < 0f || v > 4096f) {
                    throw IllegalArgumentException("$context values must be in [0, 4096], got $v")
                }
                v
            }
            when (nums.size) {
                1 -> SnapshotInsetsDp(nums[0], nums[0], nums[0], nums[0])
                2 -> SnapshotInsetsDp(nums[0], nums[1], nums[0], nums[1])
                4 -> SnapshotInsetsDp(nums[0], nums[1], nums[2], nums[3])
                else -> throw IllegalArgumentException(
                    "$context array must have 1, 2, or 4 elements ([all], [v, h], or [top, right, bottom, left])"
                )
            }
        }
        is JsonValue.JsonObject -> {
            for (k in value.entries.keys) {
                if (k !in setOf("top", "right", "bottom", "left")) {
                    throw IllegalArgumentException("Unknown key '$k' in $context; expected top, right, bottom, left")
                }
            }
            fun side(name: String): Float {
                val raw = optField(value, name) ?: return 0f
                val v = raw.asDoubleOrNull()?.toFloat()
                    ?: throw IllegalArgumentException("$context.$name must be a finite number")
                if (!v.isFinite() || v < 0f || v > 4096f) {
                    throw IllegalArgumentException("$context.$name must be in [0, 4096], got $v")
                }
                return v
            }
            SnapshotInsetsDp(side("top"), side("right"), side("bottom"), side("left"))
        }
        is JsonValue.JsonNumber -> {
            val v = value.asDoubleOrNull()?.toFloat()
                ?: throw IllegalArgumentException("$context must be a finite number")
            if (!v.isFinite() || v < 0f || v > 4096f) {
                throw IllegalArgumentException("$context must be in [0, 4096], got $v")
            }
            SnapshotInsetsDp(v, v, v, v)
        }
        else -> throw IllegalArgumentException(
            "$context must be 'T,R,B,L', [top, right, bottom, left], or {top, right, bottom, left}"
        )
    }
}

internal fun parseCropValue(value: JsonValue, context: String): CropSpec {
    return when (value) {
        is JsonValue.JsonString -> SnapshotArgs.parseCrop(value.value)
        is JsonValue.JsonArray -> {
            if (value.items.size != 4) {
                throw IllegalArgumentException("$context array must contain 4 numbers [x, y, width, height]")
            }
            val vals = value.items.map { item ->
                val v = item.asDoubleOrNull()?.toFloat()
                    ?: throw IllegalArgumentException("$context array must contain finite numbers")
                if (!v.isFinite()) throw IllegalArgumentException("$context values must be finite")
                v
            }
            if (vals[0] < 0f || vals[1] < 0f || vals[2] <= 0f || vals[3] <= 0f) {
                throw IllegalArgumentException("$context requires x >= 0, y >= 0, width > 0, height > 0")
            }
            if (vals[0] > 16_384f || vals[1] > 16_384f || vals[2] > 16_384f || vals[3] > 16_384f) {
                throw IllegalArgumentException("$context rectangle bounds must be <= 16384 dp")
            }
            CropSpec.ByRectDp(vals[0], vals[1], vals[2], vals[3])
        }
        else -> throw IllegalArgumentException("$context must be a key/path string, 'x,y,w,h', or [x, y, w, h]")
    }
}
