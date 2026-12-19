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

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString

/**
 * Replays deterministic [ScriptEvent] sequences against a live [HeadlessComposeHost], resolving
 * semantic keys dynamically, maintaining pointer/modifier/drag state, dispatching pointer, key,
 * IME, and semantic actions, and applying live environment updates without remounting.
 */
internal class SkikoScriptDispatcher(
    private val host: HeadlessComposeHost,
    private val applyChrome: Boolean = false,
) {
    private var lastPointerPx: Offset = Offset.Zero
    private var dragStartPx: Offset? = null
    private val pressedButtons = LinkedHashSet<PointerButtonKind>()
    private var shiftHeld: Boolean = false
    private var ctrlHeld: Boolean = false
    private var altHeld: Boolean = false
    private var metaHeld: Boolean = false
    private var activeModifiers: KeyModifiers = KeyModifiers()
    private val warnings = ArrayList<String>()

    /** Returns and clears all non-fatal warnings collected during event dispatch. */
    fun consumeWarnings(): List<String> {
        if (warnings.isEmpty()) return emptyList()
        val copy = warnings.toList()
        warnings.clear()
        return copy
    }

    /** Dispatches [events] in order against [host], returning any non-fatal warnings collected. */
    fun dispatchAll(events: List<ScriptEvent>, fps: Double = 60.0): List<String> {
        warnings.clear()
        val safeFps = fps.takeIf { it.isFinite() && it > 0.0 } ?: 60.0
        for (event in events) {
            if (event.timeSeconds > host.virtualTimeSeconds) {
                host.stepTo(event.timeSeconds, safeFps)
            }
            dispatchEvent(event, safeFps)
            host.performSingleFrame(host.virtualTimeNanos)
        }
        return consumeWarnings()
    }

    /** Dispatches a single [event] immediately at the host's current virtual time. */
    fun dispatchEvent(event: ScriptEvent, fps: Double = 60.0) {
        when (event) {
            is ScriptEvent.Move -> handleMove(event)
            is ScriptEvent.PointerDown -> handlePointerDown(event)
            is ScriptEvent.PointerUp -> handlePointerUp(event)
            is ScriptEvent.Scroll -> handleScroll(event)
            is ScriptEvent.KeyDown -> handleKey(event.keyName, KeyEventType.KeyDown, event.modifiers)
            is ScriptEvent.KeyUp -> handleKey(event.keyName, KeyEventType.KeyUp, event.modifiers)
            is ScriptEvent.TextInput -> handleTextInput(event.text)
            is ScriptEvent.FocusKey -> handleFocusKey(event.key)
            is ScriptEvent.AwaitKey -> handleAwaitKey(event.key, event.waitSeconds, fps)
            is ScriptEvent.Mark -> Unit
            is ScriptEvent.Resize -> {
                host.resize(
                    widthDp = event.widthDp,
                    heightDp = event.heightDp,
                    scale = host.currentEnv.device.scale,
                    fontScale = host.currentEnv.fontScale,
                )
            }
            is ScriptEvent.SetDevice -> handleSetDevice(event.deviceSpec)
            is ScriptEvent.SetTheme -> {
                val nextTheme = SnapshotTheme.parse(event.themeName)
                host.updateEnv(host.currentEnv.copy(theme = nextTheme))
            }
            is ScriptEvent.SetPreferences -> {
                host.updateEnv(host.currentEnv.copy(preferences = event.preferences))
            }
            is ScriptEvent.SetTextScale -> {
                host.resize(
                    widthDp = host.currentEnv.device.widthDp,
                    heightDp = host.currentEnv.device.heightDp,
                    scale = host.currentEnv.device.scale,
                    fontScale = event.fontScale,
                )
            }
            is ScriptEvent.SetSafeArea -> {
                host.updateEnv(host.currentEnv.copy(safeArea = event.safeArea))
            }
            is ScriptEvent.SetKeyboardInset -> {
                host.updateEnv(host.currentEnv.copy(keyboardInsetDp = event.insetDp))
            }
            is ScriptEvent.SnapNow -> handleSnapNow(event)
            is ScriptEvent.TreeNow -> handleTreeNow(event)
            is ScriptEvent.SemanticActionEvent -> handleSemanticAction(event)
        }
    }

    private fun handleMove(event: ScriptEvent.Move) {
        val rawTargetPx = resolveTargetPx(event.target, isRelativeToDrag = true)
        if (rawTargetPx == null) {
            warnings.add("script: move target not found: ${event.target}")
            return
        }
        val pos = if (event.target is ScriptTarget.ByKey && event.towardFraction < 1f && dragStartPx != null) {
            val start = dragStartPx!!
            val f = event.towardFraction.coerceIn(0f, 1f)
            Offset(
                x = start.x + (rawTargetPx.x - start.x) * f,
                y = start.y + (rawTargetPx.y - start.y) * f,
            )
        } else {
            rawTargetPx
        }
        lastPointerPx = pos
        val isTouch = host.currentEnv.device.isTouch
        host.sendPointerEvent(
            eventType = PointerEventType.Move,
            position = pos,
            type = if (isTouch) PointerType.Touch else PointerType.Mouse,
            buttons = buildPointerButtons(),
            keyboardModifiers = buildKeyboardModifiers(activeModifiers),
            button = null,
        )
    }

    private fun handlePointerDown(event: ScriptEvent.PointerDown) {
        val pos = resolveTargetPx(event.target, isRelativeToDrag = false)
        if (pos == null) {
            warnings.add("script: pointer down target not found: ${event.target}")
            return
        }
        lastPointerPx = pos
        if (pressedButtons.isEmpty()) {
            dragStartPx = pos
        }
        pressedButtons.add(event.button)
        val isTouch = host.currentEnv.device.isTouch
        host.sendPointerEvent(
            eventType = PointerEventType.Press,
            position = pos,
            type = if (isTouch) PointerType.Touch else PointerType.Mouse,
            buttons = buildPointerButtons(),
            keyboardModifiers = buildKeyboardModifiers(activeModifiers),
            button = if (isTouch) null else mapPointerButton(event.button),
        )
    }

    private fun handlePointerUp(event: ScriptEvent.PointerUp) {
        val pos = resolveTargetPx(event.target, isRelativeToDrag = true) ?: lastPointerPx
        lastPointerPx = pos
        pressedButtons.remove(event.button)
        val isTouch = host.currentEnv.device.isTouch
        host.sendPointerEvent(
            eventType = PointerEventType.Release,
            position = pos,
            type = if (isTouch) PointerType.Touch else PointerType.Mouse,
            buttons = buildPointerButtons(),
            keyboardModifiers = buildKeyboardModifiers(activeModifiers),
            button = if (isTouch) null else mapPointerButton(event.button),
        )
        if (pressedButtons.isEmpty()) {
            dragStartPx = null
        }
    }

    private fun handleScroll(event: ScriptEvent.Scroll) {
        val pos = resolveTargetPx(event.target, isRelativeToDrag = false) ?: lastPointerPx
        if (event.target !is ScriptTarget.RelativeDp) {
            lastPointerPx = pos
        }
        val isTouch = host.currentEnv.device.isTouch
        // Skiko's desktop wheel handler multiplies scrollDelta by ~64dp per notch.
        val wheelDelta = Offset(event.deltaX / 64f, event.deltaY / 64f)
        host.sendPointerEvent(
            eventType = PointerEventType.Scroll,
            position = pos,
            scrollDelta = wheelDelta,
            type = if (isTouch) PointerType.Touch else PointerType.Mouse,
            buttons = buildPointerButtons(),
            keyboardModifiers = buildKeyboardModifiers(activeModifiers),
            button = null,
        )
    }

    private fun handleKey(rawName: String, eventType: KeyEventType, mods: KeyModifiers) {
        val lowerName = rawName.trim().lowercase()
        val isPressed = eventType == KeyEventType.KeyDown
        when (lowerName) {
            "shift" -> shiftHeld = isPressed
            "ctrl", "control" -> ctrlHeld = isPressed
            "alt" -> altHeld = isPressed
            "meta", "cmd", "command", "super" -> metaHeld = isPressed
        }
        val heldModifiers = KeyModifiers(
            shift = shiftHeld,
            ctrl = ctrlHeld,
            alt = altHeld,
            meta = metaHeld,
            cmd = metaHeld,
        )
        val effectiveMods = KeyModifiers(
            shift = mods.shift || heldModifiers.shift,
            ctrl = mods.ctrl || heldModifiers.ctrl,
            alt = mods.alt || heldModifiers.alt,
            meta = mods.meta || heldModifiers.meta,
            cmd = mods.cmd || heldModifiers.cmd,
        )
        activeModifiers = heldModifiers
        host.updateKeyboardModifiers(buildKeyboardModifiers(if (isPressed) effectiveMods else heldModifiers))

        val mapped = mapKeySpec(rawName, effectiveMods)
        val keyEvent = KeyEvent(
            key = mapped.key,
            type = eventType,
            codePoint = mapped.codePoint,
            isCtrlPressed = effectiveMods.ctrl,
            isMetaPressed = effectiveMods.meta || effectiveMods.cmd,
            isAltPressed = effectiveMods.alt,
            isShiftPressed = effectiveMods.shift,
        )
        val consumed = host.sendKeyEvent(keyEvent)

        // When Compose key handlers don't consume editing keys, fall back to the active headless IME session.
        if (!consumed && isPressed && host.textInputService.hasActiveInputSession) {
            val noShortcutMods = !effectiveMods.ctrl && !effectiveMods.alt && !effectiveMods.meta && !effectiveMods.cmd
            when (mapped.key) {
                Key.Backspace -> host.textInputService.deleteBackward()
                Key.Delete -> host.textInputService.deleteForward()
                Key.Enter -> {
                    if (noShortcutMods && effectiveMods.shift) {
                        host.textInputService.commitText("\n")
                    } else {
                        host.textInputService.performImeAction()
                    }
                }
                else -> {
                    if (noShortcutMods && mapped.textToCommit != null) {
                        host.textInputService.commitText(mapped.textToCommit)
                    }
                }
            }
        }
    }

    private fun handleTextInput(text: String) {
        if (text.isEmpty()) return
        if (host.textInputService.commitText(text)) {
            return
        }
        // Fallback when no text input session is active: dispatch synthetic KeyDown/KeyUp per glyph.
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val glyph = if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
                val pair = text.substring(i, i + 2)
                i += 2
                pair
            } else {
                i++
                c.toString()
            }
            val cp = if (glyph.length == 2) {
                Character.toCodePointFallback(glyph[0], glyph[1])
            } else {
                glyph[0].code
            }
            val mapped = mapKeySpec(glyph, KeyModifiers())
            val down = KeyEvent(key = mapped.key, type = KeyEventType.KeyDown, codePoint = cp)
            val up = KeyEvent(key = mapped.key, type = KeyEventType.KeyUp, codePoint = cp)
            host.sendKeyEvent(down)
            host.sendKeyEvent(up)
        }
    }

    private fun handleFocusKey(key: String) {
        val node = findLiveSemanticsNode(key)
        if (node == null) {
            warnings.add("script: focus_key target not found: '$key'")
            return
        }
        val focusAction = node.config.getOrElseNullable(SemanticsActions.RequestFocus) { null }?.action
        if (focusAction != null && focusAction()) {
            return
        }
        // Fallback: click the center of the node to request focus.
        val rect = runCatching { node.boundsInRoot }.getOrNull()
        if (rect != null && rect.width > 0f && rect.height > 0f) {
            val center = Offset(rect.left + rect.width / 2f, rect.top + rect.height / 2f)
            val isTouch = host.currentEnv.device.isTouch
            val pType = if (isTouch) PointerType.Touch else PointerType.Mouse
            host.sendPointerEvent(PointerEventType.Move, center, type = pType)
            host.sendPointerEvent(
                PointerEventType.Press,
                center,
                type = pType,
                buttons = PointerButtons(isPrimaryPressed = true),
                button = if (isTouch) null else PointerButton.Primary,
            )
            host.sendPointerEvent(
                PointerEventType.Release,
                center,
                type = pType,
                buttons = PointerButtons(),
                button = if (isTouch) null else PointerButton.Primary,
            )
            lastPointerPx = center
        } else {
            warnings.add("script: focus_key '$key' has no RequestFocus action or non-empty bounds")
        }
    }

    private fun handleAwaitKey(key: String, waitSeconds: Double, fps: Double, maxFrames: Int = 60_000) {
        if (resolveNodeByKey(host.captureSemanticsTree(), key) != null) return
        val safeFps = fps.takeIf { it.isFinite() && it > 0.0 } ?: 60.0
        val deadlineNanos = host.virtualTimeNanos + (waitSeconds.coerceAtLeast(0.0) * 1_000_000_000.0).toLong()
        val stepNanos = (1_000_000_000.0 / safeFps).toLong().coerceAtLeast(1L)
        var frames = 0
        while (host.virtualTimeNanos < deadlineNanos) {
            if (frames >= maxFrames) {
                warnings.add("script: await_key exceeded maxFrames=$maxFrames waiting for '$key'")
                return
            }
            val nextNanos = (host.virtualTimeNanos + stepNanos).coerceAtMost(deadlineNanos)
            if (nextNanos <= host.virtualTimeNanos) break
            host.performSingleFrame(nextNanos)
            frames++
            if (resolveNodeByKey(host.captureSemanticsTree(), key) != null) return
        }
        warnings.add("script: await_key timed out after ${waitSeconds}s waiting for '$key'")
    }

    private fun handleSetDevice(deviceSpec: String) {
        val profile = DevicePresets.parseOrFind(deviceSpec)
        val env = host.currentEnv
        host.updateEnv(
            env.copy(
                device = profile,
                safeArea = profile.safeArea,
            )
        )
    }

    private fun handleSnapNow(event: ScriptEvent.SnapNow) {
        val (fullImage, chromeWarnings) = host.captureRgba(applyChrome = applyChrome)
        warnings.addAll(chromeWarnings)
        val finalImage = if (event.crop != null) {
            val tree = host.captureSemanticsTree()
            val rect = resolveSingleCropRect(tree, event.crop, fullImage.width, fullImage.height)
            if (rect != null) {
                cropRgba(fullImage, rect)
            } else {
                warnings.add("script: snap crop target not found: ${event.crop}")
                fullImage
            }
        } else {
            fullImage
        }
        val png = SnapshotIo.encodePng(finalImage)
        SnapshotIo.writeBytesFile(event.outPath, png)
    }

    private fun handleTreeNow(event: ScriptEvent.TreeNow) {
        val tree = host.captureSemanticsTree()
        SnapshotIo.writeTextFile(event.outPath, tree.toJson().toJsonString(pretty = true))
    }

    private fun handleSemanticAction(event: ScriptEvent.SemanticActionEvent) {
        val ok = performSemanticAction(
            host = host,
            nodeId = null,
            key = event.key,
            action = event.action,
            text = event.text,
        )
        if (!ok) {
            warnings.add("script: semantic action '${event.action}' failed for key '${event.key}'")
        }
    }

    private fun resolveTargetPx(target: ScriptTarget, isRelativeToDrag: Boolean): Offset? {
        val scale = host.currentEnv.device.scale.takeIf { it.isFinite() && it > 0f } ?: 1f
        return when (target) {
            is ScriptTarget.ByKey -> {
                val tree = host.captureSemanticsTree()
                val node = resolveNodeByKey(tree, target.key) ?: return null
                val b = node.boundsPx
                if (b.size < 4) return null
                Offset(b[0] + b[2] / 2f, b[1] + b[3] / 2f)
            }
            is ScriptTarget.ByPointDp -> Offset(target.x * scale, target.y * scale)
            is ScriptTarget.RelativeDp -> {
                val base = if (isRelativeToDrag) (dragStartPx ?: lastPointerPx) else lastPointerPx
                Offset(base.x + target.dx * scale, base.y + target.dy * scale)
            }
        }
    }

    private fun findLiveSemanticsNode(key: String): SemanticsNode? {
        val tree = host.captureSemanticsTree()
        val snapNode = resolveNodeByKey(tree, key) ?: return null
        return findLiveSemanticsNodeById(host, snapNode.id)
    }

    private fun buildPointerButtons(): PointerButtons = PointerButtons(
        isPrimaryPressed = PointerButtonKind.Primary in pressedButtons,
        isSecondaryPressed = PointerButtonKind.Secondary in pressedButtons,
        isTertiaryPressed = PointerButtonKind.Middle in pressedButtons,
        isBackPressed = PointerButtonKind.Back in pressedButtons,
        isForwardPressed = PointerButtonKind.Forward in pressedButtons,
    )

    private fun buildKeyboardModifiers(mods: KeyModifiers): PointerKeyboardModifiers =
        PointerKeyboardModifiers(
            isCtrlPressed = mods.ctrl,
            isMetaPressed = mods.meta || mods.cmd,
            isAltPressed = mods.alt,
            isShiftPressed = mods.shift,
        )

    private fun mapPointerButton(button: PointerButtonKind): PointerButton = when (button) {
        PointerButtonKind.Primary -> PointerButton.Primary
        PointerButtonKind.Secondary -> PointerButton.Secondary
        PointerButtonKind.Middle -> PointerButton.Tertiary
        PointerButtonKind.Back -> PointerButton.Back
        PointerButtonKind.Forward -> PointerButton.Forward
    }

    private data class MappedKey(
        val key: Key,
        val codePoint: Int,
        val textToCommit: String? = null,
    )

    private fun mapKeySpec(rawName: String, mods: KeyModifiers): MappedKey {
        val normalized = rawName.trim()
        val lower = normalized.lowercase()
        when (lower) {
            "enter", "return" -> return MappedKey(Key.Enter, '\n'.code)
            "escape", "esc" -> return MappedKey(Key.Escape, 0)
            "tab" -> return MappedKey(Key.Tab, '\t'.code)
            "backspace" -> return MappedKey(Key.Backspace, 0)
            "space", "spacebar" -> return MappedKey(Key.Spacebar, ' '.code, " ")
            "arrowup", "up" -> return MappedKey(Key.DirectionUp, 0)
            "arrowdown", "down" -> return MappedKey(Key.DirectionDown, 0)
            "arrowleft", "left" -> return MappedKey(Key.DirectionLeft, 0)
            "arrowright", "right" -> return MappedKey(Key.DirectionRight, 0)
            "home" -> return MappedKey(Key.MoveHome, 0)
            "end" -> return MappedKey(Key.MoveEnd, 0)
            "pageup", "page-up", "page_up" -> return MappedKey(Key.PageUp, 0)
            "pagedown", "page-down", "page_down" -> return MappedKey(Key.PageDown, 0)
            "delete", "del" -> return MappedKey(Key.Delete, 0)
            "insert", "ins" -> return MappedKey(Key.Insert, 0)
            "shift" -> return MappedKey(Key.ShiftLeft, 0)
            "ctrl", "control" -> return MappedKey(Key.CtrlLeft, 0)
            "alt" -> return MappedKey(Key.AltLeft, 0)
            "meta", "cmd", "command", "super" -> return MappedKey(Key.MetaLeft, 0)
            "f1" -> return MappedKey(Key.F1, 0)
            "f2" -> return MappedKey(Key.F2, 0)
            "f3" -> return MappedKey(Key.F3, 0)
            "f4" -> return MappedKey(Key.F4, 0)
            "f5" -> return MappedKey(Key.F5, 0)
            "f6" -> return MappedKey(Key.F6, 0)
            "f7" -> return MappedKey(Key.F7, 0)
            "f8" -> return MappedKey(Key.F8, 0)
            "f9" -> return MappedKey(Key.F9, 0)
            "f10" -> return MappedKey(Key.F10, 0)
            "f11" -> return MappedKey(Key.F11, 0)
            "f12" -> return MappedKey(Key.F12, 0)
        }
        if (rawName == " ") return MappedKey(Key.Spacebar, ' '.code, " ")
        if (rawName.length == 1) {
            val ch = rawName[0]
            val lowerCh = ch.lowercaseChar()
            val effectiveChar = if (ch.isLetter()) {
                if (mods.shift || ch.isUpperCase()) ch.uppercaseChar() else ch.lowercaseChar()
            } else {
                ch
            }
            val key = when (lowerCh) {
                'a' -> Key.A
                'b' -> Key.B
                'c' -> Key.C
                'd' -> Key.D
                'e' -> Key.E
                'f' -> Key.F
                'g' -> Key.G
                'h' -> Key.H
                'i' -> Key.I
                'j' -> Key.J
                'k' -> Key.K
                'l' -> Key.L
                'm' -> Key.M
                'n' -> Key.N
                'o' -> Key.O
                'p' -> Key.P
                'q' -> Key.Q
                'r' -> Key.R
                's' -> Key.S
                't' -> Key.T
                'u' -> Key.U
                'v' -> Key.V
                'w' -> Key.W
                'x' -> Key.X
                'y' -> Key.Y
                'z' -> Key.Z
                '0' -> Key.Zero
                '1' -> Key.One
                '2' -> Key.Two
                '3' -> Key.Three
                '4' -> Key.Four
                '5' -> Key.Five
                '6' -> Key.Six
                '7' -> Key.Seven
                '8' -> Key.Eight
                '9' -> Key.Nine
                '-' -> Key.Minus
                '=' -> Key.Equals
                '[' -> Key.LeftBracket
                ']' -> Key.RightBracket
                '\\' -> Key.Backslash
                ';' -> Key.Semicolon
                '\'' -> Key.Apostrophe
                ',' -> Key.Comma
                '.' -> Key.Period
                '/' -> Key.Slash
                '`' -> Key.Grave
                ' ' -> Key.Spacebar
                else -> Key.Unknown
            }
            return MappedKey(key, effectiveChar.code, effectiveChar.toString())
        }
        return MappedKey(Key.Unknown, 0)
    }

    private object Character {
        fun toCodePointFallback(high: Char, low: Char): Int {
            return (((high.code - 0xD800) shl 10) or (low.code - 0xDC00)) + 0x10000
        }
    }
}

/**
 * Executes a semantic action on the matching live [SemanticsNode] inside [host].
 */
internal fun performSemanticAction(
    host: HeadlessComposeHost,
    nodeId: Int?,
    key: String?,
    action: String,
    text: String?,
): Boolean {
    val targetId = nodeId ?: run {
        if (key.isNullOrBlank()) return false
        resolveNodeByKey(host.captureSemanticsTree(), key)?.id ?: return false
    }
    val node = findLiveSemanticsNodeById(host, targetId) ?: return false
    val config = node.config
    val normalized = action.trim().lowercase().replace('_', '-')
    val handled = when (normalized) {
        "click", "tap", "onclick" ->
            config.getOrElseNullable(SemanticsActions.OnClick) { null }?.action?.invoke() ?: false
        "long-click", "longclick", "onlongclick" ->
            config.getOrElseNullable(SemanticsActions.OnLongClick) { null }?.action?.invoke() ?: false
        "focus", "request-focus", "requestfocus" ->
            config.getOrElseNullable(SemanticsActions.RequestFocus) { null }?.action?.invoke() ?: false
        "expand" ->
            config.getOrElseNullable(SemanticsActions.Expand) { null }?.action?.invoke() ?: false
        "collapse" ->
            config.getOrElseNullable(SemanticsActions.Collapse) { null }?.action?.invoke() ?: false
        "dismiss" ->
            config.getOrElseNullable(SemanticsActions.Dismiss) { null }?.action?.invoke() ?: false
        "page-up", "pageup" ->
            config.getOrElseNullable(SemanticsActions.PageUp) { null }?.action?.invoke() ?: false
        "page-down", "pagedown" ->
            config.getOrElseNullable(SemanticsActions.PageDown) { null }?.action?.invoke() ?: false
        "page-left", "pageleft" ->
            config.getOrElseNullable(SemanticsActions.PageLeft) { null }?.action?.invoke() ?: false
        "page-right", "pageright" ->
            config.getOrElseNullable(SemanticsActions.PageRight) { null }?.action?.invoke() ?: false
        "set-text", "settext" -> {
            val act = config.getOrElseNullable(SemanticsActions.SetText) { null }?.action ?: return false
            act(AnnotatedString(text ?: ""))
        }
        "insert-text", "inserttext", "insert-text-at-cursor" -> {
            val act = config.getOrElseNullable(SemanticsActions.InsertTextAtCursor) { null }?.action ?: return false
            act(AnnotatedString(text ?: ""))
        }
        "ime", "ime-action", "onimeaction" ->
            config.getOrElseNullable(SemanticsActions.OnImeAction) { null }?.action?.invoke() ?: false
        "copy", "copy-text" ->
            config.getOrElseNullable(SemanticsActions.CopyText) { null }?.action?.invoke() ?: false
        "cut", "cut-text" ->
            config.getOrElseNullable(SemanticsActions.CutText) { null }?.action?.invoke() ?: false
        "paste", "paste-text" ->
            config.getOrElseNullable(SemanticsActions.PasteText) { null }?.action?.invoke() ?: false
        "scroll-into-view", "scrollintoview" -> {
            val rect = runCatching { node.boundsInRoot }.getOrNull() ?: return false
            val vp = host.viewportSizePx
            val dx = when {
                rect.left < 0f -> rect.left
                rect.right > vp.width.toFloat() -> rect.right - vp.width.toFloat()
                else -> 0f
            }
            val dy = when {
                rect.top < 0f -> rect.top
                rect.bottom > vp.height.toFloat() -> rect.bottom - vp.height.toFloat()
                else -> 0f
            }
            if (dx == 0f && dy == 0f) {
                true
            } else {
                val scrollable = findScrollableAncestorOrSelf(node)
                val scrollBy = scrollable?.config?.getOrElseNullable(SemanticsActions.ScrollBy) { null }?.action
                scrollBy?.invoke(dx, dy) ?: false
            }
        }
        else -> {
            val customLabel = if (normalized.startsWith("custom:")) action.substringAfter(':') else action
            val customs = config.getOrElseNullable(SemanticsActions.CustomActions) { null }
            customs?.firstOrNull { it.label.equals(customLabel, ignoreCase = true) }?.action?.invoke() ?: false
        }
    }
    if (handled) {
        host.performSingleFrame(host.virtualTimeNanos)
    }
    return handled
}

private fun findLiveSemanticsNodeById(host: HeadlessComposeHost, targetId: Int): SemanticsNode? {
    fun search(node: SemanticsNode): SemanticsNode? {
        if (node.id == targetId) return node
        val children = runCatching { node.children }.getOrDefault(emptyList())
        for (child in children) {
            search(child)?.let { return it }
        }
        return null
    }
    for (owner in host.semanticsOwners) {
        runCatching { owner.rootSemanticsNode }.getOrNull()?.let { search(it) }?.let { return it }
        runCatching { owner.unmergedRootSemanticsNode }.getOrNull()?.let { search(it) }?.let { return it }
    }
    return null
}

private fun findScrollableAncestorOrSelf(target: SemanticsNode): SemanticsNode? {
    var cur: SemanticsNode? = target
    while (cur != null) {
        val cfg = cur.config
        if (SemanticsActions.ScrollBy in cfg ||
            SemanticsProperties.VerticalScrollAxisRange in cfg ||
            SemanticsProperties.HorizontalScrollAxisRange in cfg
        ) {
            return cur
        }
        cur = runCatching { cur.parent }.getOrNull()
    }
    return null
}

internal fun resolveSingleCropRect(
    tree: SemanticsTreeSnapshot,
    crop: CropSpec,
    maxW: Int,
    maxH: Int,
): PixelRect? = when (crop) {
    is CropSpec.ByKey -> {
        val node = resolveNodeByKey(tree, crop.key) ?: return null
        val b = node.boundsDp
        if (b.size < 4) return null
        PixelRect.fromDpRoundedOut(
            xDp = b[0].toFloat(),
            yDp = b[1].toFloat(),
            widthDp = b[2].toFloat(),
            heightDp = b[3].toFloat(),
            scale = tree.scale,
            maxW = maxW,
            maxH = maxH,
        )
    }
    is CropSpec.ByRectDp -> PixelRect.fromDpRoundedOut(
        xDp = crop.x,
        yDp = crop.y,
        widthDp = crop.width,
        heightDp = crop.height,
        scale = tree.scale,
        maxW = maxW,
        maxH = maxH,
    )
}

internal fun resolveCropRects(
    tree: SemanticsTreeSnapshot,
    crops: List<CropSpec>,
    maxW: Int,
    maxH: Int,
    warnings: MutableList<String>,
): List<PixelRect> {
    if (crops.isEmpty()) return emptyList()
    val rects = ArrayList<PixelRect>(crops.size)
    for (crop in crops) {
        val rect = resolveSingleCropRect(tree, crop, maxW, maxH)
        if (rect != null) {
            rects.add(rect)
        } else {
            warnings.add("crop target not found or empty: $crop")
        }
    }
    return rects
}
