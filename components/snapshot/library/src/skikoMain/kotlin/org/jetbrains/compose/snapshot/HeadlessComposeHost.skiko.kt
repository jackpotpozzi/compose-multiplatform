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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionContext
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.LocalSystemTheme
import androidx.compose.ui.SystemTheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.SkiaCanvasHolder
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.DefaultArchitectureComponentsOwner
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalLocaleList
import androidx.compose.ui.platform.LocalPlatformWindowInsets
import androidx.compose.ui.platform.PlatformArchitectureComponentsOwner
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.PlatformInsets
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformWindowInsets
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.scene.hasInvalidations
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextInCodePointsCommand
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.ImeOptions
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.enableSavedStateHandles
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import org.jetbrains.skia.Color
import org.jetbrains.skia.Surface

/**
 * Deterministic, single-threaded coroutine dispatcher backed by a virtual nanosecond clock.
 *
 * All dispatched tasks run FIFO during [drain], and `delay(...)` / `withTimeout(...)` schedule
 * onto the virtual timeline instead of wall-clock time so animations and coroutines progress
 * identically across machines and targets.
 */
@OptIn(InternalCoroutinesApi::class, ExperimentalCoroutinesApi::class)
internal class HeadlessCoroutineDispatcher(
    private val currentTimeNanos: () -> Long,
) : CoroutineDispatcher(), Delay {
    private val lock = SnapshotLock()
    private val immediateQueue = ArrayDeque<Runnable>()
    private val delayedEntries = ArrayList<DelayedEntry>()
    private var nextSequence = 0L

    private class DelayedEntry(
        val deadlineNanos: Long,
        val sequence: Long,
        val continuation: CancellableContinuation<Unit>?,
        val timeoutBlock: Runnable?,
        @Volatile var cancelled: Boolean = false,
    )

    private class ImmediateTimeoutHandle : DisposableHandle {
        @Volatile
        var disposed: Boolean = false

        override fun dispose() {
            disposed = true
        }
    }

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = true

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        lock.withLock {
            immediateQueue.addLast(block)
        }
    }

    override fun scheduleResumeAfterDelay(
        timeMillis: Long,
        continuation: CancellableContinuation<Unit>,
    ) {
        if (timeMillis <= 0L) {
            lock.withLock {
                immediateQueue.addLast(Runnable {
                    if (continuation.isActive) {
                        with(continuation) { resumeUndispatched(Unit) }
                    }
                })
            }
            return
        }
        val entry = lock.withLock {
            DelayedEntry(
                deadlineNanos = saturatingAddMillisToNanos(currentTimeNanos(), timeMillis),
                sequence = nextSequence++,
                continuation = continuation,
                timeoutBlock = null,
            ).also { delayedEntries.add(it) }
        }
        // Register cancellation outside the lock because invokeOnCancellation may run synchronously.
        continuation.invokeOnCancellation { entry.cancelled = true }
    }

    override fun invokeOnTimeout(
        timeMillis: Long,
        block: Runnable,
        context: CoroutineContext,
    ): DisposableHandle {
        if (timeMillis <= 0L) {
            val handle = ImmediateTimeoutHandle()
            lock.withLock {
                immediateQueue.addLast(Runnable {
                    if (!handle.disposed) {
                        block.run()
                    }
                })
            }
            return handle
        }
        val entry = lock.withLock {
            DelayedEntry(
                deadlineNanos = saturatingAddMillisToNanos(currentTimeNanos(), timeMillis),
                sequence = nextSequence++,
                continuation = null,
                timeoutBlock = block,
            ).also { delayedEntries.add(it) }
        }
        return DisposableHandle { entry.cancelled = true }
    }

    fun hasPendingImmediateWork(): Boolean = lock.withLock { immediateQueue.isNotEmpty() }

    fun hasDueDelays(nowNanos: Long): Boolean = lock.withLock {
        delayedEntries.any { !it.cancelled && it.deadlineNanos <= nowNanos }
    }

    fun fireDueDelays(nowNanos: Long) {
        val due = lock.withLock {
            if (delayedEntries.isEmpty()) return
            delayedEntries.removeAll { it.cancelled }
            val extracted = ArrayList<DelayedEntry>()
            val iter = delayedEntries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.deadlineNanos <= nowNanos) {
                    extracted.add(entry)
                    iter.remove()
                }
            }
            extracted
        }
        if (due.isEmpty()) return
        due.sortWith(compareBy<DelayedEntry> { it.deadlineNanos }.thenBy { it.sequence })
        val toEnqueue = ArrayList<Runnable>(due.size)
        for (entry in due) {
            if (entry.cancelled) continue
            val cont = entry.continuation
            if (cont != null) {
                if (cont.isActive) {
                    toEnqueue.add(Runnable {
                        if (cont.isActive) {
                            with(cont) { resumeUndispatched(Unit) }
                        }
                    })
                }
            } else {
                entry.timeoutBlock?.let { timeoutBlock ->
                    toEnqueue.add(Runnable {
                        if (!entry.cancelled) {
                            timeoutBlock.run()
                        }
                    })
                }
            }
        }
        if (toEnqueue.isNotEmpty()) {
            lock.withLock {
                for (runnable in toEnqueue) {
                    immediateQueue.addLast(runnable)
                }
            }
        }
    }

    fun drain(maxTasks: Int = 100_000) {
        var executed = 0
        while (true) {
            val task = lock.withLock {
                if (immediateQueue.isEmpty()) {
                    null
                } else if (executed >= maxTasks) {
                    throw IllegalStateException(
                        "HeadlessCoroutineDispatcher exceeded maxTasks=$maxTasks during drain (possible infinite dispatch loop)"
                    )
                } else {
                    immediateQueue.removeFirst()
                }
            } ?: break
            executed++
            task.run()
        }
    }

    private fun saturatingAddMillisToNanos(baseNanos: Long, millis: Long): Long {
        val maxMillis = (Long.MAX_VALUE - baseNanos.coerceAtLeast(0L)) / 1_000_000L
        return if (millis >= maxMillis) Long.MAX_VALUE else baseNanos + millis * 1_000_000L
    }
}

/** Mutable [WindowInfo] implementation for headless Compose scenes (always reports focused). */
internal class SnapshotWindowInfo(
    initialSizePx: IntSize,
    initialDensity: Density,
) : WindowInfo {
    private val _isWindowFocused = mutableStateOf(true)
    private val _keyboardModifiers = mutableStateOf(PointerKeyboardModifiers())
    private val _containerSize = mutableStateOf(initialSizePx)
    private val _containerDpSize = mutableStateOf(computeDpSize(initialSizePx, initialDensity))

    override var isWindowFocused: Boolean
        get() = _isWindowFocused.value
        set(value) { _isWindowFocused.value = value }

    override var keyboardModifiers: PointerKeyboardModifiers
        get() = _keyboardModifiers.value
        set(value) { _keyboardModifiers.value = value }

    override var containerSize: IntSize
        get() = _containerSize.value
        set(value) { _containerSize.value = value }

    override var containerDpSize: DpSize
        get() = _containerDpSize.value
        set(value) { _containerDpSize.value = value }

    fun updateSize(sizePx: IntSize, density: Density) {
        containerSize = sizePx
        containerDpSize = computeDpSize(sizePx, density)
    }

    private fun computeDpSize(sizePx: IntSize, density: Density): DpSize {
        val d = density.density.takeIf { it.isFinite() && it > 0f } ?: 1f
        return DpSize((sizePx.width / d).dp, (sizePx.height / d).dp)
    }
}

/**
 * Simulated [PlatformWindowInsets] driven reactively from [envState], translating dp safe-area
 * insets and simulated IME/keyboard height into exact pixel insets scaled by device density.
 */
internal class SimulatedPlatformWindowInsets(
    private val envState: MutableState<SnapshotEnv>,
    private val includeSafeInsets: Boolean = true,
    private val includeIme: Boolean = true,
) : PlatformWindowInsets {
    private fun px(dp: Float): Int {
        if (!dp.isFinite() || dp <= 0f) return 0
        val scale = envState.value.device.scale.takeIf { it.isFinite() && it > 0f } ?: 1f
        return (dp * scale).roundToInt().coerceIn(0, 0xFFFF)
    }

    override val statusBars: PlatformInsets
        get() = if (!includeSafeInsets) {
            PlatformInsets.Zero
        } else {
            PlatformInsets(
                getTop = { px(envState.value.safeArea.top) },
            )
        }

    override val navigationBars: PlatformInsets
        get() = if (!includeSafeInsets) {
            PlatformInsets.Zero
        } else {
            PlatformInsets(
                getBottom = { px(envState.value.safeArea.bottom) },
            )
        }

    override val displayCutout: PlatformInsets
        get() = if (!includeSafeInsets) {
            PlatformInsets.Zero
        } else {
            PlatformInsets(
                getLeft = { if (envState.value.safeArea.left > 0f) px(envState.value.safeArea.left) else 0 },
                getTop = { if (envState.value.safeArea.top > 0f) px(envState.value.safeArea.top) else 0 },
                getRight = { if (envState.value.safeArea.right > 0f) px(envState.value.safeArea.right) else 0 },
            )
        }

    override val displayCutouts: List<Rect>
        get() {
            if (!includeSafeInsets) return emptyList()
            val env = envState.value
            if (!env.device.isMobile) return emptyList()
            val scale = env.device.scale.takeIf { it.isFinite() && it > 0f } ?: 1f
            val topPx = px(env.safeArea.top)
            val leftPx = px(env.safeArea.left)
            val wPx = env.device.widthPx.toFloat()
            val hPx = env.device.heightPx.toFloat()
            val cutouts = ArrayList<Rect>(2)
            if (topPx > 0) {
                val cw = (64f * scale).coerceAtMost(wPx)
                val cx = (wPx - cw) / 2f
                cutouts.add(Rect(cx, 0f, cx + cw, topPx.toFloat()))
            }
            if (leftPx > 0) {
                val ch = (64f * scale).coerceAtMost(hPx)
                val cy = (hPx - ch) / 2f
                cutouts.add(Rect(0f, cy, leftPx.toFloat(), cy + ch))
            }
            return cutouts
        }

    override val systemBars: PlatformInsets
        get() = if (!includeSafeInsets) {
            PlatformInsets.Zero
        } else {
            PlatformInsets(
                getLeft = { px(envState.value.safeArea.left) },
                getTop = { px(envState.value.safeArea.top) },
                getRight = { px(envState.value.safeArea.right) },
                getBottom = { px(envState.value.safeArea.bottom) },
            )
        }

    override val ime: PlatformInsets
        get() = if (!includeIme) {
            PlatformInsets.Zero
        } else {
            PlatformInsets(
                getBottom = { px(envState.value.keyboardInsetDp) },
            )
        }

    override val mandatorySystemGestures: PlatformInsets
        get() = systemBars

    override val systemGestures: PlatformInsets
        get() = systemBars

    override val tappableElement: PlatformInsets
        get() = statusBars

    override fun excluding(safeInsets: Boolean, ime: Boolean): PlatformWindowInsets =
        SimulatedPlatformWindowInsets(
            envState = envState,
            includeSafeInsets = this.includeSafeInsets && !safeInsets,
            includeIme = this.includeIme && !ime,
        )
}

/** In-memory clipboard used during headless snapshot rendering. */
internal class HeadlessClipboard : Clipboard {
    var currentEntry: ClipEntry? = null
        private set

    override suspend fun getClipEntry(): ClipEntry? = currentEntry

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        currentEntry = clipEntry
    }
}

/** URI handler that records all opened URIs without invoking OS handlers. */
internal class RecordingUriHandler : UriHandler {
    private val _openedUris = ArrayList<String>()
    val openedUris: List<String> get() = _openedUris.toList()

    override fun openUri(uri: String) {
        _openedUris.add(uri)
    }

    fun clear() {
        _openedUris.clear()
    }
}

/** Input mode manager initialized from device touch capability. */
internal class HeadlessInputModeManager(
    initialInputMode: InputMode,
) : InputModeManager {
    private val _inputMode = mutableStateOf(initialInputMode)

    override var inputMode: InputMode
        get() = _inputMode.value
        set(value) { _inputMode.value = value }

    override fun requestInputMode(inputMode: InputMode): Boolean {
        return if (inputMode == InputMode.Touch || inputMode == InputMode.Keyboard) {
            this.inputMode = inputMode
            true
        } else {
            false
        }
    }
}

/**
 * Text input service supporting both legacy [androidx.compose.ui.text.input.PlatformTextInputService]
 * (`TextField`, `BasicTextField(value = ...)`) and modern [PlatformTextInputMethodRequest]
 * (`BasicTextField(state = ...)`).
 */
@Suppress("DEPRECATION")
internal class HeadlessTextInputService : androidx.compose.ui.text.input.PlatformTextInputService {
    private var legacyOnEditCommand: ((List<EditCommand>) -> Unit)? = null
    private var legacyOnImeAction: ((ImeAction) -> Unit)? = null
    private var legacyImeOptions: ImeOptions = ImeOptions.Default
    private var activeMethodRequest: PlatformTextInputMethodRequest? = null

    var lastValue: TextFieldValue? = null
        private set

    var isSoftwareKeyboardVisible: Boolean = false
        private set

    val hasActiveInputSession: Boolean
        get() = activeMethodRequest != null || legacyOnEditCommand != null

    override fun startInput(
        value: TextFieldValue,
        imeOptions: ImeOptions,
        onEditCommand: (List<EditCommand>) -> Unit,
        onImeActionPerformed: (ImeAction) -> Unit,
    ) {
        lastValue = value
        legacyImeOptions = imeOptions
        legacyOnEditCommand = onEditCommand
        legacyOnImeAction = onImeActionPerformed
    }

    override fun stopInput() {
        legacyOnEditCommand = null
        legacyOnImeAction = null
        isSoftwareKeyboardVisible = false
    }

    override fun showSoftwareKeyboard() {
        isSoftwareKeyboardVisible = true
    }

    override fun hideSoftwareKeyboard() {
        isSoftwareKeyboardVisible = false
    }

    override fun updateState(oldValue: TextFieldValue?, newValue: TextFieldValue) {
        lastValue = newValue
    }

    suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing {
        activeMethodRequest = request
        isSoftwareKeyboardVisible = true
        try {
            awaitCancellation()
        } finally {
            if (activeMethodRequest === request) {
                activeMethodRequest = null
                isSoftwareKeyboardVisible = false
            }
        }
    }

    fun commitText(text: String): Boolean {
        val modern = activeMethodRequest
        if (modern != null) {
            modern.editText { commitText(text, 1) }
            return true
        }
        val legacy = legacyOnEditCommand
        if (legacy != null) {
            legacy(listOf(CommitTextCommand(text, 1)))
            return true
        }
        return false
    }

    fun deleteBackward(): Boolean {
        val modern = activeMethodRequest
        if (modern != null) {
            modern.editText { deleteSurroundingTextInCodePoints(1, 0) }
            return true
        }
        val legacy = legacyOnEditCommand
        if (legacy != null) {
            legacy(listOf(DeleteSurroundingTextInCodePointsCommand(1, 0)))
            return true
        }
        return false
    }

    fun deleteForward(): Boolean {
        val modern = activeMethodRequest
        if (modern != null) {
            modern.editText { deleteSurroundingTextInCodePoints(0, 1) }
            return true
        }
        val legacy = legacyOnEditCommand
        if (legacy != null) {
            legacy(listOf(DeleteSurroundingTextInCodePointsCommand(0, 1)))
            return true
        }
        return false
    }

    fun performImeAction(defaultAction: ImeAction = ImeAction.Done): Boolean {
        val modern = activeMethodRequest
        if (modern != null) {
            val cb = modern.onImeAction ?: return false
            val action = modern.imeOptions.imeAction.takeIf {
                it != ImeAction.Default && it != ImeAction.Unspecified
            } ?: defaultAction
            if (action == ImeAction.None) return false
            cb(action)
            return true
        }
        val legacy = legacyOnImeAction
        if (legacy != null) {
            val action = legacyImeOptions.imeAction.takeIf {
                it != ImeAction.Default && it != ImeAction.Unspecified
            } ?: defaultAction
            if (action == ImeAction.None) return false
            legacy(action)
            return true
        }
        return false
    }
}

/**
 * Offscreen, zero-window Compose Multiplatform renderer powered by [CanvasLayersComposeScene],
 * [FrameRecomposer], a virtual nanosecond clock, and a Skia raster [Surface].
 */
internal class HeadlessComposeHost(
    initialEnv: SnapshotEnv,
    content: @Composable SnapshotEnv.() -> Unit,
) : AutoCloseable {
    companion object {
        private const val MAX_SURFACE_BYTES: Long = 256L * 1024L * 1024L
    }

    @Volatile
    var virtualTimeNanos: Long = 0L
        private set

    val virtualTimeSeconds: Double
        get() = virtualTimeNanos.toDouble() / 1_000_000_000.0

    private val envState: MutableState<SnapshotEnv> = mutableStateOf(initialEnv)
    private val contentState: MutableState<@Composable SnapshotEnv.() -> Unit> = mutableStateOf(content)
    private var mountRevision by mutableStateOf(0)

    var currentEnv: SnapshotEnv
        get() = envState.value
        private set(value) { envState.value = value }

    private var widthPx: Int = initialEnv.device.widthPx.coerceAtLeast(1)
    private var heightPx: Int = initialEnv.device.heightPx.coerceAtLeast(1)
    private var currentDensity: Density = Density(
        density = initialEnv.device.scale.takeIf { it.isFinite() && it > 0f } ?: 1f,
        fontScale = initialEnv.fontScale.takeIf { it.isFinite() && it > 0f } ?: 1f,
    )

    val viewportSizePx: IntSize
        get() = IntSize(widthPx, heightPx)

    private var surface: Surface? = null
    private val canvasHolder = SkiaCanvasHolder()

    private val dispatcher = HeadlessCoroutineDispatcher { virtualTimeNanos }
    private var mainToken: HeadlessMainDispatcher.BindingToken? = null
    private var frameRecomposer: FrameRecomposer? = null

    private val windowInfo = SnapshotWindowInfo(IntSize(widthPx, heightPx), currentDensity)
    private val simulatedInsets = SimulatedPlatformWindowInsets(envState)
    val clipboard = HeadlessClipboard()
    val uriHandler = RecordingUriHandler()
    val inputModeManager = HeadlessInputModeManager(
        if (initialEnv.device.isTouch) InputMode.Touch else InputMode.Keyboard
    )
    val textInputService = HeadlessTextInputService()

    private val archOwner = DefaultArchitectureComponentsOwner(enforceMainThread = false)

    @Suppress("DEPRECATION")
    private val defaultLocaleList: LocaleList = LocaleList.current
    private var cachedLocaleTag: String? = initialEnv.locale
    private var cachedLocaleList: LocaleList = parseLocaleList(initialEnv.locale, defaultLocaleList)

    private val fontResolver: FontFamily.Resolver by lazy(LazyThreadSafetyMode.NONE) {
        createFontFamilyResolver()
    }

    private val semanticsOwnersSet = mutableStateSetOf<SemanticsOwner>()
    val semanticsOwners: Collection<SemanticsOwner>
        get() = semanticsOwnersSet

    private val platformContext = object : PlatformContext, PlatformContext.SemanticsOwnerListener {
        override val windowInfo: WindowInfo
            get() = this@HeadlessComposeHost.windowInfo

        override val taskDispatchers = object : androidx.compose.ui.platform.TaskDispatchers {
            override val Default = this@HeadlessComposeHost.dispatcher
            override val IO = this@HeadlessComposeHost.dispatcher
        }

        override val architectureComponentsOwner: PlatformArchitectureComponentsOwner
            get() = this@HeadlessComposeHost.archOwner

        override val localeList: LocaleList
            get() = resolveLocaleList(currentEnv.locale)

        override val inputModeManager: InputModeManager
            get() = this@HeadlessComposeHost.inputModeManager

        @Suppress("DEPRECATION")
        override val textInputService: androidx.compose.ui.text.input.PlatformTextInputService
            get() = this@HeadlessComposeHost.textInputService

        override suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing {
            this@HeadlessComposeHost.textInputService.startInputMethod(request)
        }

        override val windowInsets: PlatformWindowInsets
            get() = simulatedInsets

        override val semanticsOwnerListener: PlatformContext.SemanticsOwnerListener
            get() = this

        override val clipboard: Clipboard
            get() = this@HeadlessComposeHost.clipboard

        override val uriHandler: UriHandler
            get() = this@HeadlessComposeHost.uriHandler

        override val fontFamilyResolver: FontFamily.Resolver
            get() = this@HeadlessComposeHost.fontResolver

        override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) {
            semanticsOwnersSet.add(semanticsOwner)
        }

        override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) {
            semanticsOwnersSet.remove(semanticsOwner)
        }

        override fun onSemanticsChange(semanticsOwner: SemanticsOwner) = Unit

        override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) = Unit
    }

    private var scene: ComposeScene? = null
    private var isClosed = false

    init {
        try {
            registerSkikoComposeImplementation()
            archOwner.enableSavedStateHandles()
            archOwner.setLifecycleState(Lifecycle.State.RESUMED)
            surface = allocateRasterSurface(widthPx, heightPx)
            mainToken = HeadlessMainDispatcher.bind(dispatcher)
            val recomposer = FrameRecomposer(dispatcher)
            frameRecomposer = recomposer
            val createdScene = CanvasLayersComposeScene(
                frameRecomposer = recomposer,
                density = currentDensity,
                layoutDirection = initialEnv.layoutDirection,
                size = IntSize(widthPx, heightPx),
                platformContext = platformContext,
            )
            scene = createdScene
            createdScene.setContent {
                val env = envState.value
                val screenContent = contentState.value
                val revision = mountRevision
                val density = Density(
                    density = env.device.scale.takeIf { it.isFinite() && it > 0f } ?: 1f,
                    fontScale = env.fontScale.takeIf { it.isFinite() && it > 0f } ?: 1f,
                )
                val localeList = resolveLocaleList(env.locale)
                @Suppress("DEPRECATION")
                val systemTheme = if (env.isDark) SystemTheme.Dark else SystemTheme.Light
                val providableLocaleList = LocalLocaleList as? ProvidableCompositionLocal<LocaleList>
                @Suppress("DEPRECATION")
                val provided = buildList {
                    add(LocalSystemTheme provides systemTheme)
                    add(LocalPlatformWindowInsets provides simulatedInsets)
                    add(LocalSnapshotEnv provides env)
                    add(LocalDensity provides density)
                    add(LocalLayoutDirection provides env.layoutDirection)
                    if (providableLocaleList != null) {
                        add(providableLocaleList provides localeList)
                    }
                }.toTypedArray()
                CompositionLocalProvider(*provided) {
                    key(revision) {
                        screenContent.invoke(env)
                    }
                }
            }
            performSingleFrame(virtualTimeNanos)
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    /** Replaces the active screen composable, resetting remembered state via [mountRevision]. */
    fun setContent(content: @Composable SnapshotEnv.() -> Unit) {
        checkNotClosed()
        mountRevision++
        contentState.value = content
        performSingleFrame(virtualTimeNanos)
    }

    /**
     * Runs [passes] warmup frames at the current [virtualTimeNanos] without advancing virtual time,
     * so initial `LaunchedEffect`, `BoxWithConstraints`, and `SubcomposeLayout` passes settle at `t = 0.0`.
     */
    fun warmup(passes: Int = 2) {
        checkNotClosed()
        val count = passes.coerceAtLeast(1)
        repeat(count) {
            performSingleFrame(virtualTimeNanos)
        }
    }

    /** Performs one deterministic frame at [frameTimeNanos]: delays, snapshots, recompose, layout. */
    fun performSingleFrame(frameTimeNanos: Long = virtualTimeNanos) {
        checkNotClosed()
        if (frameTimeNanos > virtualTimeNanos) {
            virtualTimeNanos = frameTimeNanos
        }
        val activeRecomposer = requireNotNull(frameRecomposer)
        val activeScene = requireNotNull(scene)
        dispatcher.fireDueDelays(virtualTimeNanos)
        Snapshot.sendApplyNotifications()
        dispatcher.drain()
        activeRecomposer.performFrame(virtualTimeNanos)
        dispatcher.drain()
        Snapshot.sendApplyNotifications()
        dispatcher.drain()
        activeScene.measureAndLayout()
        dispatcher.drain()
    }

    /**
     * Advances [virtualTimeNanos] to [targetSeconds] in fixed `1 / fps` steps, executing one frame
     * per step so time-based animations and coroutine delays advance smoothly and deterministically.
     */
    fun stepTo(targetSeconds: Double, fps: Double = 60.0, maxFrames: Int = 1_000_000) {
        checkNotClosed()
        val safeFps = fps.takeIf { it.isFinite() && it > 0.0 } ?: 60.0
        val targetNanos = (targetSeconds.coerceAtLeast(0.0) * 1_000_000_000.0).roundToLong()
        if (targetNanos <= virtualTimeNanos) {
            performSingleFrame(virtualTimeNanos)
            return
        }
        val stepNanos = (1_000_000_000.0 / safeFps).roundToLong().coerceAtLeast(1L)
        var frames = 0
        while (virtualTimeNanos < targetNanos) {
            if (frames >= maxFrames) {
                throw IllegalStateException(
                    "HeadlessComposeHost.stepTo($targetSeconds, fps=$safeFps) exceeded maxFrames=$maxFrames"
                )
            }
            val remaining = targetNanos - virtualTimeNanos
            val next = if (remaining <= stepNanos + 1L) targetNanos else virtualTimeNanos + stepNanos
            performSingleFrame(next)
            frames++
        }
    }

    /**
     * Pumps frames until recomposition, layout, pending coroutine tasks, and optional [settleReady]
     * all report idle (or [maxPasses] frames have elapsed). Always runs at least 2 warmup frames so
     * initial `LaunchedEffect`, `BoxWithConstraints`, and `SubcomposeLayout` passes complete.
     *
     * @return `true` if the host converged before exhausting [maxPasses], `false` otherwise.
     */
    fun settle(
        maxPasses: Int = 120,
        fps: Double = 60.0,
        settleReady: (() -> Boolean)? = null,
    ): Boolean {
        checkNotClosed()
        val safeFps = fps.takeIf { it.isFinite() && it > 0.0 } ?: 60.0
        val stepNanos = (1_000_000_000.0 / safeFps).roundToLong().coerceAtLeast(1L)
        val minWarmup = 2
        val limit = maxPasses.coerceAtLeast(minWarmup)
        for (pass in 1..limit) {
            val nextNanos = if (pass == 1) virtualTimeNanos else virtualTimeNanos + stepNanos
            performSingleFrame(nextNanos)
            if (pass >= minWarmup) {
                Snapshot.sendApplyNotifications()
                val ready = settleReady == null || settleReady()
                val workIdle = !dispatcher.hasPendingImmediateWork() &&
                    !dispatcher.hasDueDelays(virtualTimeNanos) &&
                    !(frameRecomposer?.hasPendingWork() ?: false)
                if (workIdle && ready) {
                    val activeScene = scene
                    val activeSurface = surface
                    if (activeScene != null && activeScene.hasInvalidations() && activeSurface != null) {
                        // Draw once to clear BaseComposeScene.hasForcedDraw and run draw-phase snapshot reads.
                        activeSurface.canvas.clear(Color.TRANSPARENT)
                        canvasHolder.drawInto(activeSurface.canvas, activeScene::draw)
                        Snapshot.sendApplyNotifications()
                        dispatcher.drain()
                    }
                    val settled = !dispatcher.hasPendingImmediateWork() &&
                        !dispatcher.hasDueDelays(virtualTimeNanos) &&
                        !(frameRecomposer?.hasPendingWork() ?: false) &&
                        !(activeScene?.hasInvalidations() ?: false)
                    if (settled) {
                        return true
                    }
                }
            }
        }
        return false
    }

    /**
     * Dynamically updates viewport dimensions, density scale, and font scale. Recreates the
     * backing raster [Surface] only when the rounded pixel dimensions actually change.
     */
    fun resize(widthDp: Float, heightDp: Float, scale: Float, fontScale: Float) {
        checkNotClosed()
        val safeScale = scale.takeIf { it.isFinite() && it > 0f } ?: currentDensity.density
        val safeFontScale = fontScale.takeIf { it.isFinite() && it > 0f } ?: currentDensity.fontScale
        val newEnv = currentEnv.copy(
            device = currentEnv.device.copy(
                widthDp = widthDp,
                heightDp = heightDp,
                scale = safeScale,
            ),
            fontScale = safeFontScale,
        )
        applyEnvUpdate(newEnv)
    }

    /** Updates the reactive [SnapshotEnv] live without discarding state or remounting content. */
    fun updateEnv(newEnv: SnapshotEnv) {
        checkNotClosed()
        applyEnvUpdate(newEnv)
    }

    private fun applyEnvUpdate(newEnv: SnapshotEnv) {
        val newScale = newEnv.device.scale.takeIf { it.isFinite() && it > 0f } ?: 1f
        val newFontScale = newEnv.fontScale.takeIf { it.isFinite() && it > 0f } ?: 1f
        val newWidthPx = newEnv.device.widthPx.coerceAtLeast(1)
        val newHeightPx = newEnv.device.heightPx.coerceAtLeast(1)
        val newDensity = Density(density = newScale, fontScale = newFontScale)

        if (newWidthPx != widthPx || newHeightPx != heightPx) {
            val replacement = allocateRasterSurface(newWidthPx, newHeightPx)
            val previous = surface
            surface = replacement
            previous?.close()
            widthPx = newWidthPx
            heightPx = newHeightPx
        }

        val activeScene = requireNotNull(scene)
        currentDensity = newDensity
        currentEnv = newEnv
        activeScene.density = newDensity
        activeScene.layoutDirection = newEnv.layoutDirection
        activeScene.size = IntSize(newWidthPx, newHeightPx)
        windowInfo.updateSize(IntSize(newWidthPx, newHeightPx), newDensity)
        val targetInputMode = if (newEnv.device.isTouch) InputMode.Touch else InputMode.Keyboard
        if (inputModeManager.inputMode != targetInputMode) {
            inputModeManager.inputMode = targetInputMode
        }
        performSingleFrame(virtualTimeNanos)
    }

    /**
     * Renders the current scene into the raster Skia [Surface], reads canonical straight-alpha
     * RGBA8888 sRGB pixels, and optionally overlays simulated system chrome.
     */
    fun captureRgba(applyChrome: Boolean = false): Pair<RgbaImage, List<String>> {
        checkNotClosed()
        val activeScene = requireNotNull(scene)
        val activeSurface = requireNotNull(surface)
        activeScene.measureAndLayout()
        activeSurface.canvas.clear(Color.TRANSPARENT)
        canvasHolder.drawInto(activeSurface.canvas, activeScene::draw)
        val image = readSurfaceRgbaSkiko(activeSurface)
        val warnings = if (applyChrome) {
            SystemChromePainter.paintChrome(image, currentEnv.device, currentEnv.isDark)
        } else {
            emptyList()
        }
        return image to warnings
    }

    /** Captures a structured semantics snapshot tagged with the current virtual timestamp and env. */
    fun captureSemanticsTree(): SemanticsTreeSnapshot {
        checkNotClosed()
        val envAtNow = currentEnv.copy(virtualTimeSeconds = virtualTimeSeconds)
        return org.jetbrains.compose.snapshot.captureSemanticsTree(
            owners = semanticsOwners,
            env = envAtNow,
            viewportPx = IntSize(widthPx, heightPx),
        )
    }

    fun sendPointerEvent(
        eventType: PointerEventType,
        position: Offset,
        scrollDelta: Offset = Offset.Zero,
        timeMillis: Long = virtualTimeNanos / 1_000_000L,
        type: PointerType = if (currentEnv.device.isTouch) PointerType.Touch else PointerType.Mouse,
        buttons: PointerButtons? = null,
        keyboardModifiers: PointerKeyboardModifiers? = null,
        button: PointerButton? = null,
    ) {
        checkNotClosed()
        requireNotNull(scene).sendPointerEvent(
            eventType = eventType,
            position = position,
            scrollDelta = scrollDelta,
            timeMillis = timeMillis,
            type = type,
            buttons = buttons,
            keyboardModifiers = keyboardModifiers,
            nativeEvent = null,
            button = button,
        )
    }

    fun sendKeyEvent(event: KeyEvent): Boolean {
        checkNotClosed()
        return requireNotNull(scene).sendKeyEvent(event)
    }

    fun updateKeyboardModifiers(modifiers: PointerKeyboardModifiers) {
        windowInfo.keyboardModifiers = modifiers
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        runQuietly { archOwner.setLifecycleState(Lifecycle.State.DESTROYED) }
        runQuietly { archOwner.viewModelStore.clear() }
        runQuietly { scene?.close() }
        scene = null
        runQuietly { frameRecomposer?.close() }
        frameRecomposer = null
        runQuietly { dispatcher.drain() }
        runQuietly { surface?.close() }
        surface = null
        mainToken?.let { token ->
            mainToken = null
            HeadlessMainDispatcher.unbind(token)
        }
    }

    private fun allocateRasterSurface(widthPx: Int, heightPx: Int): Surface {
        val w = widthPx.coerceAtLeast(1)
        val h = heightPx.coerceAtLeast(1)
        val rowBytes = w.toLong() * 4L
        val totalBytes = rowBytes * h.toLong()
        require(rowBytes <= Int.MAX_VALUE && totalBytes <= MAX_SURFACE_BYTES) {
            "Requested surface ${w}x${h} ($totalBytes bytes) exceeds maximum allowed buffer size ($MAX_SURFACE_BYTES bytes)"
        }
        return Surface.makeRasterN32Premul(w, h)
    }

    private fun resolveLocaleList(tag: String?): LocaleList {
        if (tag == cachedLocaleTag) return cachedLocaleList
        val parsed = parseLocaleList(tag, defaultLocaleList)
        cachedLocaleTag = tag
        cachedLocaleList = parsed
        return parsed
    }

    private fun parseLocaleList(tag: String?, fallback: LocaleList): LocaleList {
        if (tag.isNullOrBlank()) return fallback
        return try {
            LocaleList(tag)
        } catch (_: Exception) {
            fallback
        }
    }

    private inline fun runQuietly(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
        }
    }

    private fun checkNotClosed() {
        check(!isClosed) { "HeadlessComposeHost has already been closed" }
    }
}
