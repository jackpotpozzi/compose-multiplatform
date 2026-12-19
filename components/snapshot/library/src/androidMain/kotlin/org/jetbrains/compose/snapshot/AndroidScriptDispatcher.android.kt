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

import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.MotionEvent.PointerCoords
import android.view.MotionEvent.PointerProperties
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.input.key.KeyEvent as ComposeKeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.ViewConfigurationCompat
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Dispatches deterministic [ScriptEvent] sequences against a live [AndroidSnapshotHost] using
 * authentic Android [MotionEvent], [KeyEvent], and Compose [SemanticsActions] APIs.
 */
class AndroidScriptDispatcher(
    private val host: AndroidSnapshotHost,
) {
    private var currentX: Float = 0f
    private var currentY: Float = 0f
    private var dragStartX: Float? = null
    private var dragStartY: Float? = null
    private var pointerDown: Boolean = false
    private var downTimeMs: Long = 0L
    private var activeButton: PointerButtonKind = PointerButtonKind.Primary
    private val keyDownTimesMs = HashMap<Int, Long>()
    private var heldModifierMeta: Int = 0
    private var activeMetaState: Int = 0

    val warnings: MutableList<String> = ArrayList()

    /**
     * Executes [events] in order, advancing the host's virtual clock monotonically to each event's
     * timestamp and flushing composition/layout/semantics after each step.
     */
    fun dispatchAll(
        events: List<ScriptEvent>,
        fps: Double = 60.0,
        onSnap: ((ScriptEvent.SnapNow) -> Unit)? = null,
        onTree: ((ScriptEvent.TreeNow) -> Unit)? = null,
    ): Int {
        var dispatched = 0
        for (event in events) {
            if (event.timeSeconds > host.virtualTimeSeconds) {
                host.advanceTo(event.timeSeconds, fps)
            }
            if (dispatchOne(event, fps, onSnap, onTree)) {
                dispatched++
            }
            host.drainAndLayout()
        }
        return dispatched
    }

    /**
     * Dispatches a single [ScriptEvent] immediately at the host's current virtual time.
     */
    fun dispatchOne(
        event: ScriptEvent,
        fps: Double = 60.0,
        onSnap: ((ScriptEvent.SnapNow) -> Unit)? = null,
        onTree: ((ScriptEvent.TreeNow) -> Unit)? = null,
    ): Boolean {
        val nowMs = (host.virtualTimeSeconds * 1000.0).toLong().coerceAtLeast(1L)
        return when (event) {
            is ScriptEvent.Move -> {
                val (rawX, rawY) = resolvePointPx(event.target, isMove = true, towardFraction = event.towardFraction)
                    ?: run {
                        warnings.add("move target not found: ${event.target}")
                        return false
                    }
                currentX = rawX
                currentY = rawY
                if (pointerDown) {
                    dispatchMotion(
                        action = MotionEvent.ACTION_MOVE,
                        x = rawX,
                        y = rawY,
                        downTime = downTimeMs,
                        eventTime = nowMs,
                        button = activeButton,
                        isTouch = host.env.device.isTouch,
                    )
                } else if (!host.env.device.isTouch) {
                    dispatchMotion(
                        action = MotionEvent.ACTION_HOVER_MOVE,
                        x = rawX,
                        y = rawY,
                        downTime = nowMs,
                        eventTime = nowMs,
                        button = PointerButtonKind.Primary,
                        isTouch = false,
                    )
                }
                true
            }

            is ScriptEvent.PointerDown -> {
                val (px, py) = resolvePointPx(event.target, isMove = false, towardFraction = 1f)
                    ?: run {
                        warnings.add("pointer down target not found: ${event.target}")
                        return false
                    }
                currentX = px
                currentY = py
                dragStartX = px
                dragStartY = py
                pointerDown = true
                downTimeMs = nowMs
                activeButton = event.button
                dispatchMotion(
                    action = MotionEvent.ACTION_DOWN,
                    x = px,
                    y = py,
                    downTime = downTimeMs,
                    eventTime = nowMs,
                    button = event.button,
                    isTouch = host.env.device.isTouch,
                )
            }

            is ScriptEvent.PointerUp -> {
                if (!pointerDown) {
                    warnings.add("ignoring stray pointer_up while pointer is not down")
                    return false
                }
                val (px, py) = resolvePointPx(event.target, isMove = true, towardFraction = 1f)
                    ?: (currentX to currentY)
                currentX = px
                currentY = py
                val dt = if (downTimeMs > 0L) downTimeMs else nowMs
                val ok = dispatchMotion(
                    action = MotionEvent.ACTION_UP,
                    x = px,
                    y = py,
                    downTime = dt,
                    eventTime = max(dt, nowMs),
                    button = event.button,
                    isTouch = host.env.device.isTouch,
                )
                pointerDown = false
                dragStartX = null
                dragStartY = null
                ok
            }

            is ScriptEvent.Scroll -> {
                val (px, py) = resolvePointPx(event.target, isMove = false, towardFraction = 1f)
                    ?: (currentX to currentY)
                currentX = px
                currentY = py
                dispatchScroll(
                    x = px,
                    y = py,
                    deltaX = event.deltaX,
                    deltaY = event.deltaY,
                    eventTime = nowMs,
                )
            }

            is ScriptEvent.KeyDown -> dispatchKey(
                keyName = event.keyName,
                action = KeyEvent.ACTION_DOWN,
                modifiers = event.modifiers,
                repeatCount = if (event.repeat) 1 else 0,
                eventTime = nowMs,
            )

            is ScriptEvent.KeyUp -> dispatchKey(
                keyName = event.keyName,
                action = KeyEvent.ACTION_UP,
                modifiers = event.modifiers,
                repeatCount = 0,
                eventTime = nowMs,
            )

            is ScriptEvent.TextInput -> dispatchTextInput(event.text, nowMs)

            is ScriptEvent.FocusKey -> {
                val resolvedId = resolveNodeByKey(host.captureSemantics(), event.key)?.id
                val ok = performSemanticActionOnOwners(
                    owners = host.semanticsOwners(),
                    nodeId = resolvedId,
                    key = event.key,
                    action = "requestFocus",
                    text = null,
                    scale = host.env.device.scale,
                )
                if (!ok) {
                    warnings.add("focus_key failed: node '${event.key}' not found or not focusable")
                }
                ok
            }

            is ScriptEvent.AwaitKey -> {
                val safeFps = fps.takeIf { it.isFinite() && it > 0.0 } ?: 60.0
                val stepNanos = max(1L, (1_000_000_000.0 / safeFps).roundToInt().toLong())
                val maxFrames = ceil(event.waitSeconds.coerceAtLeast(0.0) * safeFps).toInt().coerceIn(0, 60_000)
                if (resolveNodeByKey(host.captureSemantics(), event.key) != null) return true
                for (i in 0 until maxFrames) {
                    host.advanceFrame(stepNanos)
                    if (resolveNodeByKey(host.captureSemantics(), event.key) != null) return true
                }
                warnings.add("await_key timed out after ${event.waitSeconds}s waiting for '${event.key}'")
                false
            }

            is ScriptEvent.Mark -> true

            is ScriptEvent.Resize -> {
                val updated = host.env.device.copy(
                    widthDp = event.widthDp,
                    heightDp = event.heightDp,
                )
                host.updateEnv(host.env.copy(device = updated))
                true
            }

            is ScriptEvent.SetDevice -> {
                val device = DevicePresets.parseOrFind(event.deviceSpec)
                host.updateEnv(host.env.copy(device = device, safeArea = device.safeArea))
                true
            }

            is ScriptEvent.SetTheme -> {
                val theme = SnapshotTheme.parse(event.themeName)
                host.updateEnv(host.env.copy(theme = theme))
                true
            }

            is ScriptEvent.SetPreferences -> {
                host.updateEnv(host.env.copy(preferences = event.preferences))
                true
            }

            is ScriptEvent.SetTextScale -> {
                host.updateEnv(host.env.copy(fontScale = event.fontScale))
                true
            }

            is ScriptEvent.SetSafeArea -> {
                host.updateEnv(host.env.copy(safeArea = event.safeArea))
                true
            }

            is ScriptEvent.SetKeyboardInset -> {
                host.updateEnv(host.env.copy(keyboardInsetDp = event.insetDp))
                true
            }

            is ScriptEvent.SnapNow -> {
                if (onSnap != null) {
                    onSnap(event)
                } else {
                    val (frame, chromeWarnings) = host.captureFrame()
                    warnings.addAll(chromeWarnings)
                    val finalImg = applySingleCrop(frame, event.crop, host)
                    SnapshotIo.writeBytesFile(event.outPath, SnapshotIo.encodePng(finalImg))
                }
                true
            }

            is ScriptEvent.TreeNow -> {
                if (onTree != null) {
                    onTree(event)
                } else {
                    val tree = host.captureSemantics()
                    SnapshotIo.writeTextFile(event.outPath, tree.toJson().toJsonString(pretty = true))
                }
                true
            }

            is ScriptEvent.SemanticActionEvent -> {
                val resolvedId = resolveNodeByKey(host.captureSemantics(), event.key)?.id
                val ok = performSemanticActionOnOwners(
                    owners = host.semanticsOwners(),
                    nodeId = resolvedId,
                    key = event.key,
                    action = event.action,
                    text = event.text,
                    scale = host.env.device.scale,
                )
                if (!ok) {
                    warnings.add("semantic action '${event.action}' failed for key '${event.key}'")
                }
                ok
            }
        }
    }

    private fun resolvePointPx(
        target: ScriptTarget,
        isMove: Boolean,
        towardFraction: Float,
    ): Pair<Float, Float>? {
        val scale = host.env.device.scale.takeIf { it.isFinite() && it > 0f } ?: 1f
        return when (target) {
            is ScriptTarget.ByPointDp -> (target.x * scale) to (target.y * scale)
            is ScriptTarget.RelativeDp -> {
                val anchorX = if (isMove && dragStartX != null) dragStartX!! else currentX
                val anchorY = if (isMove && dragStartY != null) dragStartY!! else currentY
                (anchorX + target.dx * scale) to (anchorY + target.dy * scale)
            }
            is ScriptTarget.ByKey -> {
                val tree = host.captureSemantics()
                val node = resolveNodeByKey(tree, target.key) ?: return null
                val b = node.boundsPx
                if (b.size < 4) return null
                val cx = b[0] + b[2] / 2f
                val cy = b[1] + b[3] / 2f
                val frac = towardFraction.coerceIn(0f, 1f)
                if (isMove && frac < 1f && dragStartX != null && dragStartY != null) {
                    val sx = dragStartX!!
                    val sy = dragStartY!!
                    (sx + (cx - sx) * frac) to (sy + (cy - sy) * frac)
                } else {
                    cx to cy
                }
            }
        }
    }

    private fun dispatchMotion(
        action: Int,
        x: Float,
        y: Float,
        downTime: Long,
        eventTime: Long,
        button: PointerButtonKind,
        isTouch: Boolean,
    ): Boolean {
        val props = arrayOf(
            PointerProperties().apply {
                id = 0
                toolType = if (isTouch) MotionEvent.TOOL_TYPE_FINGER else MotionEvent.TOOL_TYPE_MOUSE
            }
        )
        val coords = arrayOf(
            PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_HOVER_MOVE) 0f else 1f
                size = 1f
            }
        )
        val source = if (isTouch) InputDevice.SOURCE_TOUCHSCREEN else InputDevice.SOURCE_MOUSE
        val buttonState = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_HOVER_MOVE) {
            0
        } else {
            toAndroidButtonState(button)
        }
        val event = MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            1,
            props,
            coords,
            activeMetaState,
            buttonState,
            1f,
            1f,
            0,
            0,
            source,
            0,
        )
        return try {
            if (action == MotionEvent.ACTION_HOVER_MOVE) {
                val targetView = (host.findPrimaryRootForTest() as? View) ?: host.composeView
                targetView.dispatchGenericMotionEvent(event)
            } else {
                host.composeView.dispatchTouchEvent(event)
            }
        } finally {
            event.recycle()
        }
    }

    private fun dispatchScroll(
        x: Float,
        y: Float,
        deltaX: Float,
        deltaY: Float,
        eventTime: Long,
    ): Boolean {
        val view = (host.findPrimaryRootForTest() as? View) ?: host.composeView
        val scale = host.env.device.scale.takeIf { it.isFinite() && it > 0f } ?: 1f
        val vc = ViewConfiguration.get(view.context)
        val vFactorDp = ViewConfigurationCompat.getScaledVerticalScrollFactor(vc, view.context)
            .takeIf { it.isFinite() && it > 0f }
            ?.let { it / scale }
            ?.takeIf { it.isFinite() && it > 0f } ?: 64f
        val hFactorDp = ViewConfigurationCompat.getScaledHorizontalScrollFactor(vc, view.context)
            .takeIf { it.isFinite() && it > 0f }
            ?.let { it / scale }
            ?.takeIf { it.isFinite() && it > 0f } ?: 64f

        val props = arrayOf(
            PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_MOUSE
            }
        )
        val coords = arrayOf(
            PointerCoords().apply {
                this.x = x
                this.y = y
                // Android AXIS_VSCROLL is positive when scrolling up; negate so positive deltaY scrolls down.
                setAxisValue(MotionEvent.AXIS_VSCROLL, -deltaY / vFactorDp)
                setAxisValue(MotionEvent.AXIS_HSCROLL, -deltaX / hFactorDp)
            }
        )
        val event = MotionEvent.obtain(
            eventTime,
            eventTime,
            MotionEvent.ACTION_SCROLL,
            1,
            props,
            coords,
            activeMetaState,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_MOUSE,
            0,
        )
        return try {
            view.dispatchGenericMotionEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun dispatchKey(
        keyName: String,
        action: Int,
        modifiers: KeyModifiers,
        repeatCount: Int,
        eventTime: Long,
    ): Boolean {
        val (keyCode, implicitShift) = mapKeyNameToAndroidKeyCode(keyName)
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            warnings.add("unknown key name '$keyName'")
            return false
        }
        val eventModMeta = modifiersToMetaState(modifiers, implicitShift)
        val keyModBit = modifierBitForKeyCode(keyCode)
        if (action == KeyEvent.ACTION_DOWN) {
            if (keyModBit != 0) heldModifierMeta = heldModifierMeta or keyModBit
            activeMetaState = heldModifierMeta or modifiersToMetaState(modifiers, implicitShift = false)
        } else if (action == KeyEvent.ACTION_UP) {
            if (keyModBit != 0) heldModifierMeta = heldModifierMeta and keyModBit.inv()
            activeMetaState = heldModifierMeta
        }
        val metaState = heldModifierMeta or eventModMeta
        val downTime = when (action) {
            KeyEvent.ACTION_DOWN -> {
                if (repeatCount == 0 || keyCode !in keyDownTimesMs) {
                    keyDownTimesMs[keyCode] = eventTime
                }
                keyDownTimesMs[keyCode] ?: eventTime
            }
            KeyEvent.ACTION_UP -> keyDownTimesMs.remove(keyCode) ?: eventTime
            else -> eventTime
        }

        val ev = KeyEvent(
            downTime,
            max(downTime, eventTime),
            action,
            keyCode,
            repeatCount,
            metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            0,
            InputDevice.SOURCE_KEYBOARD,
        )
        val root = host.findPrimaryRootForTest()
        val view = (root as? View) ?: host.composeView
        val handledByView = view.dispatchKeyEvent(ev)
        if (handledByView) return true
        return if (root != null && view !== root) {
            root.sendKeyEvent(ComposeKeyEvent(ev))
        } else {
            false
        }
    }

    private fun dispatchTextInput(text: String, eventTime: Long): Boolean {
        if (text.isEmpty()) return true
        // Prefer Compose SemanticsActions.InsertTextAtCursor on the focused editable node so input
        // works deterministically without an active system InputMethodManager / IME session.
        val owners = host.semanticsOwners()
        for (owner in owners) {
            val focused = findFocusedEditableNode(owner)
            if (focused != null) {
                val insertAction = focused.config.getOrElseNullable(SemanticsActions.InsertTextAtCursor) { null }
                if (insertAction?.action?.invoke(AnnotatedString(text)) == true) {
                    return true
                }
                val current = focused.config.getOrElseNullable(SemanticsProperties.EditableText) { null }?.text.orEmpty()
                val selection = focused.config.getOrElseNullable(SemanticsProperties.TextSelectionRange) { null }
                val nextText = if (selection != null) {
                    val start = selection.min.coerceIn(0, current.length)
                    val end = selection.max.coerceIn(start, current.length)
                    current.substring(0, start) + text + current.substring(end)
                } else {
                    current + text
                }
                val setTextAction = focused.config.getOrElseNullable(SemanticsActions.SetText) { null }
                if (setTextAction?.action?.invoke(AnnotatedString(nextText)) == true) {
                    return true
                }
            }
        }

        val root = host.findPrimaryRootForTest()
        val view = (root as? View) ?: host.composeView

        // Fall back to synthesized virtual keyboard key events for non-semantics text receivers.
        val kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
        val events = kcm.getEvents(text.toCharArray())
        if (events == null) {
            // Non-ASCII text fallback via active InputConnection.
            val ic = view.onCreateInputConnection(EditorInfo())
            if (ic != null && ic.commitText(text, 1)) {
                return true
            }
            warnings.add("KeyCharacterMap could not synthesize events for '$text'")
            return false
        }
        var dispatched = false
        for (rawEv in events) {
            val stamped = KeyEvent.changeTimeRepeat(rawEv, eventTime, 0)
            if (view.dispatchKeyEvent(stamped) || (root != null && view !== root && root.sendKeyEvent(ComposeKeyEvent(stamped)))) {
                dispatched = true
            }
        }
        return dispatched
    }
}

private fun modifiersToMetaState(modifiers: KeyModifiers, implicitShift: Boolean): Int {
    var metaState = 0
    if (modifiers.ctrl) metaState = metaState or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
    if (modifiers.shift || implicitShift) metaState = metaState or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
    if (modifiers.alt) metaState = metaState or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
    if (modifiers.meta || modifiers.cmd) metaState = metaState or KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
    return metaState
}

private fun modifierBitForKeyCode(keyCode: Int): Int = when (keyCode) {
    KeyEvent.KEYCODE_SHIFT_LEFT -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
    KeyEvent.KEYCODE_SHIFT_RIGHT -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_RIGHT_ON
    KeyEvent.KEYCODE_CTRL_LEFT -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
    KeyEvent.KEYCODE_CTRL_RIGHT -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_RIGHT_ON
    KeyEvent.KEYCODE_ALT_LEFT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
    KeyEvent.KEYCODE_ALT_RIGHT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
    KeyEvent.KEYCODE_META_LEFT -> KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
    KeyEvent.KEYCODE_META_RIGHT -> KeyEvent.META_META_ON or KeyEvent.META_META_RIGHT_ON
    else -> 0
}

private fun applySingleCrop(
    image: RgbaImage,
    crop: CropSpec?,
    host: AndroidSnapshotHost,
): RgbaImage {
    if (crop == null) return image
    val scale = host.env.device.scale
    val rect = when (crop) {
        is CropSpec.ByRectDp -> PixelRect.fromDpRoundedOut(
            xDp = crop.x,
            yDp = crop.y,
            widthDp = crop.width,
            heightDp = crop.height,
            scale = scale,
            maxW = image.width,
            maxH = image.height,
        ) ?: throw IllegalArgumentException("Crop rect $crop does not overlap frame ${image.width}x${image.height}")
        is CropSpec.ByKey -> {
            val tree = host.captureSemantics()
            val node = resolveNodeByKey(tree, crop.key)
                ?: throw IllegalArgumentException("Crop key '${crop.key}' not found in semantics tree")
            val b = node.boundsPx
            PixelRect(b[0], b[1], b[2], b[3]).clampedTo(image.width, image.height)
                ?: throw IllegalArgumentException("Crop node '${crop.key}' has empty bounds outside frame")
        }
    }
    return cropRgba(image, rect)
}

private fun toAndroidButtonState(button: PointerButtonKind): Int = when (button) {
    PointerButtonKind.Primary -> MotionEvent.BUTTON_PRIMARY
    PointerButtonKind.Secondary -> MotionEvent.BUTTON_SECONDARY
    PointerButtonKind.Middle -> MotionEvent.BUTTON_TERTIARY
    PointerButtonKind.Back -> MotionEvent.BUTTON_BACK
    PointerButtonKind.Forward -> MotionEvent.BUTTON_FORWARD
}

internal fun mapKeyNameToAndroidKeyCode(keyName: String): Pair<Int, Boolean> {
    if (keyName.length == 1) {
        val ch = keyName[0]
        return when (ch) {
            in 'a'..'z' -> (KeyEvent.KEYCODE_A + (ch - 'a')) to false
            in 'A'..'Z' -> (KeyEvent.KEYCODE_A + (ch - 'A')) to true
            in '0'..'9' -> (KeyEvent.KEYCODE_0 + (ch - '0')) to false
            ' ' -> KeyEvent.KEYCODE_SPACE to false
            '\n', '\r' -> KeyEvent.KEYCODE_ENTER to false
            '\t' -> KeyEvent.KEYCODE_TAB to false
            '-' -> KeyEvent.KEYCODE_MINUS to false
            '_' -> KeyEvent.KEYCODE_MINUS to true
            '=' -> KeyEvent.KEYCODE_EQUALS to false
            '+' -> KeyEvent.KEYCODE_EQUALS to true
            '[' -> KeyEvent.KEYCODE_LEFT_BRACKET to false
            '{' -> KeyEvent.KEYCODE_LEFT_BRACKET to true
            ']' -> KeyEvent.KEYCODE_RIGHT_BRACKET to false
            '}' -> KeyEvent.KEYCODE_RIGHT_BRACKET to true
            '\\' -> KeyEvent.KEYCODE_BACKSLASH to false
            '|' -> KeyEvent.KEYCODE_BACKSLASH to true
            ';' -> KeyEvent.KEYCODE_SEMICOLON to false
            ':' -> KeyEvent.KEYCODE_SEMICOLON to true
            '\'' -> KeyEvent.KEYCODE_APOSTROPHE to false
            '"' -> KeyEvent.KEYCODE_APOSTROPHE to true
            ',' -> KeyEvent.KEYCODE_COMMA to false
            '<' -> KeyEvent.KEYCODE_COMMA to true
            '.' -> KeyEvent.KEYCODE_PERIOD to false
            '>' -> KeyEvent.KEYCODE_PERIOD to true
            '/' -> KeyEvent.KEYCODE_SLASH to false
            '?' -> KeyEvent.KEYCODE_SLASH to true
            '`' -> KeyEvent.KEYCODE_GRAVE to false
            '~' -> KeyEvent.KEYCODE_GRAVE to true
            '!' -> KeyEvent.KEYCODE_1 to true
            '@' -> KeyEvent.KEYCODE_2 to true
            '#' -> KeyEvent.KEYCODE_3 to true
            '$' -> KeyEvent.KEYCODE_4 to true
            '%' -> KeyEvent.KEYCODE_5 to true
            '^' -> KeyEvent.KEYCODE_6 to true
            '&' -> KeyEvent.KEYCODE_7 to true
            '*' -> KeyEvent.KEYCODE_8 to true
            '(' -> KeyEvent.KEYCODE_9 to true
            ')' -> KeyEvent.KEYCODE_0 to true
            else -> KeyEvent.KEYCODE_UNKNOWN to false
        }
    }

    val normalized = keyName.trim().lowercase().replace('-', '_').replace(' ', '_')
    val code = when (normalized) {
        "enter", "return" -> KeyEvent.KEYCODE_ENTER
        "tab" -> KeyEvent.KEYCODE_TAB
        "escape", "esc" -> KeyEvent.KEYCODE_ESCAPE
        "backspace" -> KeyEvent.KEYCODE_DEL
        "delete", "del", "forward_delete" -> KeyEvent.KEYCODE_FORWARD_DEL
        "space", "spacebar" -> KeyEvent.KEYCODE_SPACE
        "arrowup", "arrow_up", "up" -> KeyEvent.KEYCODE_DPAD_UP
        "arrowdown", "arrow_down", "down" -> KeyEvent.KEYCODE_DPAD_DOWN
        "arrowleft", "arrow_left", "left" -> KeyEvent.KEYCODE_DPAD_LEFT
        "arrowright", "arrow_right", "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
        "home", "move_home" -> KeyEvent.KEYCODE_MOVE_HOME
        "end", "move_end" -> KeyEvent.KEYCODE_MOVE_END
        "pageup", "page_up" -> KeyEvent.KEYCODE_PAGE_UP
        "pagedown", "page_down" -> KeyEvent.KEYCODE_PAGE_DOWN
        "back" -> KeyEvent.KEYCODE_BACK
        "shift", "shift_left" -> KeyEvent.KEYCODE_SHIFT_LEFT
        "shift_right" -> KeyEvent.KEYCODE_SHIFT_RIGHT
        "ctrl", "control", "ctrl_left", "control_left" -> KeyEvent.KEYCODE_CTRL_LEFT
        "ctrl_right", "control_right" -> KeyEvent.KEYCODE_CTRL_RIGHT
        "alt", "alt_left" -> KeyEvent.KEYCODE_ALT_LEFT
        "alt_right" -> KeyEvent.KEYCODE_ALT_RIGHT
        "meta", "cmd", "command", "super", "meta_left" -> KeyEvent.KEYCODE_META_LEFT
        "meta_right" -> KeyEvent.KEYCODE_META_RIGHT
        "f1" -> KeyEvent.KEYCODE_F1
        "f2" -> KeyEvent.KEYCODE_F2
        "f3" -> KeyEvent.KEYCODE_F3
        "f4" -> KeyEvent.KEYCODE_F4
        "f5" -> KeyEvent.KEYCODE_F5
        "f6" -> KeyEvent.KEYCODE_F6
        "f7" -> KeyEvent.KEYCODE_F7
        "f8" -> KeyEvent.KEYCODE_F8
        "f9" -> KeyEvent.KEYCODE_F9
        "f10" -> KeyEvent.KEYCODE_F10
        "f11" -> KeyEvent.KEYCODE_F11
        "f12" -> KeyEvent.KEYCODE_F12
        else -> KeyEvent.KEYCODE_UNKNOWN
    }
    return code to false
}

private fun findFocusedEditableNode(owner: SemanticsOwner): SemanticsNode? {
    fun walk(node: SemanticsNode): SemanticsNode? {
        val cfg = node.config
        val isFocused = cfg.getOrElseNullable(SemanticsProperties.Focused) { false } == true
        val isEditable = SemanticsActions.InsertTextAtCursor in cfg || SemanticsActions.SetText in cfg
        if (isFocused && isEditable) return node
        for (child in node.children) {
            walk(child)?.let { return it }
        }
        return null
    }
    return runCatching { walk(owner.rootSemanticsNode) }.getOrNull()
        ?: runCatching { walk(owner.unmergedRootSemanticsNode) }.getOrNull()
}

/**
 * Resolves a live [SemanticsNode] across [owners] and invokes the requested Compose semantic action.
 */
internal fun performSemanticActionOnOwners(
    owners: List<SemanticsOwner>,
    nodeId: Int?,
    key: String?,
    action: String,
    text: String?,
    scale: Float = 1f,
): Boolean {
    val node = findLiveSemanticsNode(owners, nodeId, key) ?: return false
    val cfg = node.config
    val normalized = action.trim().lowercase()
    return when {
        normalized == "onclick" || normalized == "click" || normalized == "tap" ->
            cfg.getOrElseNullable(SemanticsActions.OnClick) { null }?.action?.invoke() == true
        normalized == "onlongclick" || normalized == "longclick" || normalized == "long_click" ->
            cfg.getOrElseNullable(SemanticsActions.OnLongClick) { null }?.action?.invoke() == true
        normalized == "requestfocus" || normalized == "focus" ->
            cfg.getOrElseNullable(SemanticsActions.RequestFocus) { null }?.action?.invoke() == true
        normalized == "settext" || normalized == "set_text" ->
            cfg.getOrElseNullable(SemanticsActions.SetText) { null }?.action?.invoke(AnnotatedString(text.orEmpty())) == true
        normalized == "inserttextatcursor" || normalized == "insert_text" || normalized == "inserttext" ->
            cfg.getOrElseNullable(SemanticsActions.InsertTextAtCursor) { null }?.action?.invoke(AnnotatedString(text.orEmpty())) == true
        normalized == "scrollby" || normalized == "scroll_by" -> {
            val parts = text?.split(',')?.mapNotNull { it.trim().toFloatOrNull() }
            val dx = parts?.getOrNull(0) ?: 0f
            val dy = parts?.getOrNull(1) ?: (200f * scale)
            cfg.getOrElseNullable(SemanticsActions.ScrollBy) { null }?.action?.invoke(dx, dy) == true
        }
        normalized == "expand" ->
            cfg.getOrElseNullable(SemanticsActions.Expand) { null }?.action?.invoke() == true
        normalized == "collapse" ->
            cfg.getOrElseNullable(SemanticsActions.Collapse) { null }?.action?.invoke() == true
        normalized == "dismiss" ->
            cfg.getOrElseNullable(SemanticsActions.Dismiss) { null }?.action?.invoke() == true
        normalized == "onimeaction" || normalized == "imeaction" || normalized == "ime" ->
            cfg.getOrElseNullable(SemanticsActions.OnImeAction) { null }?.action?.invoke() == true
        normalized == "copytext" || normalized == "copy" ->
            cfg.getOrElseNullable(SemanticsActions.CopyText) { null }?.action?.invoke() == true
        normalized == "cuttext" || normalized == "cut" ->
            cfg.getOrElseNullable(SemanticsActions.CutText) { null }?.action?.invoke() == true
        normalized == "pastetext" || normalized == "paste" ->
            cfg.getOrElseNullable(SemanticsActions.PasteText) { null }?.action?.invoke() == true
        normalized == "pageup" || normalized == "page_up" ->
            cfg.getOrElseNullable(SemanticsActions.PageUp) { null }?.action?.invoke() == true
        normalized == "pagedown" || normalized == "page_down" ->
            cfg.getOrElseNullable(SemanticsActions.PageDown) { null }?.action?.invoke() == true
        normalized == "pageleft" || normalized == "page_left" ->
            cfg.getOrElseNullable(SemanticsActions.PageLeft) { null }?.action?.invoke() == true
        normalized == "pageright" || normalized == "page_right" ->
            cfg.getOrElseNullable(SemanticsActions.PageRight) { null }?.action?.invoke() == true
        normalized.startsWith("custom:") -> {
            val label = action.substringAfter(':')
            val custom = cfg.getOrElseNullable(SemanticsActions.CustomActions) { null }
                ?.firstOrNull { it.label.equals(label, ignoreCase = true) }
            custom?.action?.invoke() == true
        }
        else -> false
    }
}

private data class LiveSemanticsEntry(
    val node: SemanticsNode,
    val path: String,
    val isHidden: Boolean,
    val isPassword: Boolean,
)

private fun findLiveSemanticsNode(
    owners: List<SemanticsOwner>,
    nodeId: Int?,
    key: String?,
): SemanticsNode? {
    fun collect(
        node: SemanticsNode,
        parentPath: String,
        childIndex: Int,
        ancestorPassword: Boolean,
        ownerTag: String,
        out: MutableList<LiveSemanticsEntry>,
    ) {
        val cfg = node.config
        val testTag = cfg.getOrElseNullable(SemanticsProperties.TestTag) { null }
        val segment = when {
            parentPath.isEmpty() -> ownerTag
            !testTag.isNullOrBlank() -> testTag.trim().replace('/', '_')
            else -> childIndex.toString()
        }
        val path = if (parentPath.isEmpty()) segment else "$parentPath/$segment"
        val isPassword = ancestorPassword || SemanticsProperties.Password in cfg
        @Suppress("DEPRECATION")
        val isHidden = SemanticsProperties.HideFromAccessibility in cfg ||
            SemanticsProperties.InvisibleToUser in cfg
        out.add(LiveSemanticsEntry(node = node, path = path, isHidden = isHidden, isPassword = isPassword))
        val children = runCatching { node.children }.getOrDefault(emptyList())
        children.forEachIndexed { idx, child ->
            collect(child, path, idx, isPassword, ownerTag, out)
        }
    }

    val allEntries = ArrayList<LiveSemanticsEntry>()
    owners.forEachIndexed { ownerIdx, owner ->
        val ownerTag = if (owners.size == 1) "root" else "root$ownerIdx"
        runCatching { owner.rootSemanticsNode }.getOrNull()?.let {
            collect(it, "", 0, ancestorPassword = false, ownerTag = ownerTag, out = allEntries)
        }
    }
    owners.forEachIndexed { ownerIdx, owner ->
        val ownerTag = if (owners.size == 1) "root-unmerged" else "root$ownerIdx-unmerged"
        runCatching { owner.unmergedRootSemanticsNode }.getOrNull()?.let {
            collect(it, "", 0, ancestorPassword = false, ownerTag = ownerTag, out = allEntries)
        }
    }

    if (nodeId != null) {
        allEntries.firstOrNull { !it.isHidden && it.node.id == nodeId }?.let { return it.node }
        allEntries.firstOrNull { it.node.id == nodeId }?.let { return it.node }
    }
    if (!key.isNullOrBlank()) {
        val trimmed = key.trim()
        allEntries.firstOrNull {
            !it.isHidden && it.node.config.getOrElseNullable(SemanticsProperties.TestTag) { null } == trimmed
        }?.let { return it.node }
        allEntries.firstOrNull {
            it.node.config.getOrElseNullable(SemanticsProperties.TestTag) { null } == trimmed
        }?.let { return it.node }
        allEntries.firstOrNull { !it.isHidden && it.path == trimmed }?.let { return it.node }
        allEntries.firstOrNull { it.path == trimmed }?.let { return it.node }
        val suffix = "/$trimmed"
        allEntries.firstOrNull { !it.isHidden && it.path.endsWith(suffix) }?.let { return it.node }
        allEntries.firstOrNull { it.path.endsWith(suffix) }?.let { return it.node }
        allEntries.firstOrNull {
            !it.isHidden && it.node.config.getOrElseNullable(SemanticsProperties.ContentDescription) { null }
                ?.joinToString(", ") == trimmed
        }?.let { return it.node }
        allEntries.firstOrNull {
            !it.isHidden && !it.isPassword &&
                it.node.config.getOrElseNullable(SemanticsProperties.Text) { null }
                    ?.joinToString("\n") { a -> a.text } == trimmed
        }?.let { return it.node }
    }
    return null
}
