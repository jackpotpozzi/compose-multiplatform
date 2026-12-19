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

import android.app.Activity
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.LocaleList
import android.os.Looper
import android.util.DisplayMetrics
import android.view.PixelCopy
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.graphics.Insets
import androidx.core.view.DisplayCutoutCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.findViewTreeSavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import java.io.Closeable
import java.lang.reflect.Method
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Managed Activity handle returned by [AndroidSnapshotActivityProvider.acquireActivity].
 */
class ManagedSnapshotActivity(
    val activity: Activity,
    val ownsActivity: Boolean,
    private val onRelease: (() -> Unit)? = null,
) : Closeable {
    private var released = false

    override fun close() {
        if (released) return
        released = true
        if (ownsActivity) {
            onRelease?.invoke()
        }
    }
}

/**
 * Supplies an Android [Activity] for [AndroidSnapshotEngine] and [AndroidSnapshotHost].
 *
 * Callers running instrumented tests or custom Robolectric harnesses may register an explicit
 * factory via [setActivityFactory]. When no factory is registered, this object checks for
 * `org.robolectric.Robolectric` via reflection (with zero hard compile dependency on Robolectric
 * in `androidMain`) and builds a `ComponentActivity` (or plain `Activity`) automatically.
 */
object AndroidSnapshotActivityProvider {
    @Volatile
    private var activityFactory: (() -> Activity)? = null

    fun setActivityFactory(factory: (() -> Activity)?) {
        activityFactory = factory
    }

    fun getActivityFactory(): (() -> Activity)? = activityFactory

    fun acquireActivity(): ManagedSnapshotActivity {
        val custom = activityFactory
        if (custom != null) {
            return ManagedSnapshotActivity(activity = custom(), ownsActivity = false)
        }
        return buildRobolectricActivityOrThrow()
    }

    private fun buildRobolectricActivityOrThrow(): ManagedSnapshotActivity {
        val robolectricClass = try {
            Class.forName("org.robolectric.Robolectric")
        } catch (_: ClassNotFoundException) {
            throw IllegalStateException(
                "No Android Activity factory is registered for AndroidSnapshotEngine, and Robolectric " +
                    "is not present on the runtime classpath. Pass an Activity to AndroidSnapshotHost/" +
                    "AndroidSnapshotEngine or call AndroidSnapshotActivityProvider.setActivityFactory { ... }."
            )
        }

        val buildActivityMethod = robolectricClass.methods.firstOrNull { m ->
            m.name == "buildActivity" &&
                m.parameterTypes.size == 1 &&
                m.parameterTypes[0] == Class::class.java
        } ?: throw IllegalStateException("Could not find Robolectric.buildActivity(Class) via reflection")

        val activityClass: Class<*> = try {
            Class.forName("androidx.activity.ComponentActivity")
        } catch (_: ClassNotFoundException) {
            Activity::class.java
        }

        val controller = try {
            buildActivityMethod.invoke(null, activityClass)
        } catch (t: Throwable) {
            if (activityClass != Activity::class.java) {
                buildActivityMethod.invoke(null, Activity::class.java)
            } else {
                throw IllegalStateException("Failed to build Activity via Robolectric", t)
            }
        } ?: throw IllegalStateException("Robolectric.buildActivity returned null controller")

        val setupMethod = controller.javaClass.methods.firstOrNull { it.name == "setup" && it.parameterTypes.isEmpty() }
        val configuredController = if (setupMethod != null) setupMethod.invoke(controller) ?: controller else controller
        val getMethod = configuredController.javaClass.methods.firstOrNull { it.name == "get" && it.parameterTypes.isEmpty() }
            ?: throw IllegalStateException("ActivityController.get() not found on ${configuredController.javaClass.name}")
        val activity = getMethod.invoke(configuredController) as? Activity
            ?: throw IllegalStateException("ActivityController.get() did not return an android.app.Activity")

        val pauseMethod = configuredController.javaClass.methods.firstOrNull { it.name == "pause" && it.parameterTypes.isEmpty() }
        val stopMethod = configuredController.javaClass.methods.firstOrNull { it.name == "stop" && it.parameterTypes.isEmpty() }
        val destroyMethod = configuredController.javaClass.methods.firstOrNull { it.name == "destroy" && it.parameterTypes.isEmpty() }

        return ManagedSnapshotActivity(
            activity = activity,
            ownsActivity = true,
            onRelease = {
                ignoreErrors { pauseMethod?.invoke(configuredController) }
                ignoreErrors { stopMethod?.invoke(configuredController) }
                ignoreErrors { destroyMethod?.invoke(configuredController) }
            },
        )
    }
}

/**
 * Convenience helpers for capturing live Android [Activity] windows and [View] hierarchies
 * (including hardware-accelerated windows on API 26+ via [PixelCopy]).
 */
object AndroidLiveCapture {
    /**
     * Captures the visible content of [activity].
     *
     * Uses [PixelCopy] on API 26+ when running on a hardware-accelerated real Android window,
     * falling back cleanly to software [View.draw] under Robolectric or non-accelerated views.
     */
    fun captureActivity(
        activity: Activity,
        outPath: String? = null,
        cropPx: PixelRect? = null,
        chrome: DeviceProfile? = null,
        isDarkChrome: Boolean? = null,
    ): RgbaImage {
        val window = activity.window
            ?: throw IllegalStateException("Activity $activity has no Window to capture")
        val decorView = window.decorView
        val contentView = window.findViewById<View>(android.R.id.content) ?: decorView
        ensureMeasuredAndLaidOut(contentView)

        val rawImage = if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            decorView.isHardwareAccelerated &&
            !isRunningOnRobolectric()
        ) {
            captureWithPixelCopyOrFallback(window, contentView)
        } else {
            captureViewSoftware(contentView)
        }

        var result = if (cropPx != null) {
            val clamped = cropPx.clampedTo(rawImage.width, rawImage.height)
                ?: throw IllegalArgumentException(
                    "Crop rect $cropPx does not overlap captured activity size ${rawImage.width}x${rawImage.height}"
                )
            cropRgba(rawImage, clamped)
        } else {
            rawImage
        }

        if (chrome != null) {
            val dark = isDarkChrome ?: run {
                val nightBits = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                nightBits == Configuration.UI_MODE_NIGHT_YES
            }
            result = SystemChromePainter.withChrome(result, chrome, dark).first
        }

        if (outPath != null) {
            SnapshotIo.writeBytesFile(outPath, SnapshotIo.encodePng(result))
        }
        return result
    }

    /**
     * Captures a single Android [View] to straight RGBA8888 pixels via [Canvas] software draw.
     */
    fun captureView(
        view: View,
        outPath: String? = null,
    ): RgbaImage {
        ensureMeasuredAndLaidOut(view)
        val image = captureViewSoftware(view)
        if (outPath != null) {
            SnapshotIo.writeBytesFile(outPath, SnapshotIo.encodePng(image))
        }
        return image
    }

    /**
     * Captures the Compose semantics tree from all live [RootForTest] roots inside [view].
     */
    fun captureSemanticsTreeFromView(
        view: View,
        env: SnapshotEnv,
    ): SemanticsTreeSnapshot {
        val owners = findAllSemanticsOwners(view)
        return captureSemanticsTree(
            owners = owners,
            env = env,
            viewportPx = IntSize(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1)),
        )
    }

    private fun ensureMeasuredAndLaidOut(view: View) {
        if (view.width > 0 && view.height > 0) return
        val dm = view.resources.displayMetrics
        val w = dm.widthPixels.coerceAtLeast(1)
        val h = dm.heightPixels.coerceAtLeast(1)
        view.measure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, w, h)
    }

    private fun captureViewSoftware(view: View): RgbaImage {
        val width = view.width.coerceAtLeast(1)
        val height = view.height.coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(Color.TRANSPARENT)
            val canvas = Canvas(bitmap)
            view.draw(canvas)
            bitmapToRgbaImage(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    private fun captureWithPixelCopyOrFallback(window: Window, targetView: View): RgbaImage {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return captureViewSoftware(targetView)
        }
        val decorView = window.decorView
        val maxW = decorView.width
        val maxH = decorView.height
        if (maxW <= 0 || maxH <= 0) {
            return captureViewSoftware(targetView)
        }
        val width = targetView.width.coerceAtLeast(1)
        val height = targetView.height.coerceAtLeast(1)
        val location = IntArray(2)
        targetView.getLocationInWindow(location)
        val left = location[0].coerceIn(0, maxW - 1)
        val top = location[1].coerceIn(0, maxH - 1)
        val right = (location[0] + width).coerceIn(left + 1, maxW)
        val bottom = (location[1] + height).coerceIn(top + 1, maxH)
        val rect = Rect(left, top, right, bottom)
        val bitmap = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888)

        var copyResult = PixelCopy.ERROR_UNKNOWN
        val latch = CountDownLatch(1)
        val timedOut = AtomicBoolean(false)
        val bitmapRecycled = AtomicBoolean(false)
        fun recycleBitmapOnce() {
            if (bitmapRecycled.compareAndSet(false, true)) {
                ignoreErrors { bitmap.recycle() }
            }
        }

        val onMainThread = Looper.myLooper() == Looper.getMainLooper()
        var helperThread: HandlerThread? = null
        val handler = if (onMainThread) {
            HandlerThread("compose-snapshot-pixelcopy").also {
                it.start()
                helperThread = it
            }.let { Handler(it.looper) }
        } else {
            Handler(Looper.getMainLooper())
        }

        try {
            PixelCopy.request(
                window,
                rect,
                bitmap,
                { result ->
                    if (timedOut.get()) {
                        recycleBitmapOnce()
                    } else {
                        copyResult = result
                    }
                    latch.countDown()
                },
                handler,
            )
            val completed = latch.await(2, TimeUnit.SECONDS)
            return if (completed) {
                if (copyResult == PixelCopy.SUCCESS) {
                    bitmapToRgbaImage(bitmap)
                } else {
                    captureViewSoftware(targetView)
                }
            } else {
                timedOut.set(true)
                if (latch.count == 0L) {
                    recycleBitmapOnce()
                }
                captureViewSoftware(targetView)
            }
        } catch (_: Exception) {
            return captureViewSoftware(targetView)
        } finally {
            if (!timedOut.get()) {
                recycleBitmapOnce()
            }
            helperThread?.quitSafely()
        }
    }
}

/**
 * Real Android Compose snapshot host backed by a live [ComposeView], deterministic virtual
 * [MonotonicFrameClock], real Android [Configuration], and [WindowInsetsCompat] dispatch.
 *
 * Works identically inside Robolectric native-graphics host tests (`@GraphicsMode(NATIVE)`) and
 * on physical Android devices / instrumented tests without needing an emulator for host tests.
 */
class AndroidSnapshotHost(
    val activity: Activity,
    initialEnv: SnapshotEnv,
    initialChrome: Boolean = false,
    private val managedActivity: ManagedSnapshotActivity? = null,
    initialContent: @Composable SnapshotEnv.() -> Unit = {},
) : Closeable {
    private var virtualTimeNanos: Long = (initialEnv.virtualTimeSeconds * 1_000_000_000.0).toLong().coerceAtLeast(0L)
    private val uncaughtError = AtomicReference<Throwable?>(null)
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        uncaughtError.compareAndSet(null, throwable)
    }
    private val frameDispatcher = SnapshotFrameDispatcher { virtualTimeNanos }
    private val frameClock = VirtualAndroidFrameClock()
    private val motionDurationScale = object : MotionDurationScale {
        override val scaleFactor: Float
            get() = if (envState.value.preferences.reduceMotion) 0f else 1f
    }
    private val recomposerContext: CoroutineContext =
        frameDispatcher + frameClock + motionDurationScale + exceptionHandler
    private val recomposer = Recomposer(recomposerContext)
    private val recomposerScope = CoroutineScope(SupervisorJob() + recomposerContext)

    private var envState = mutableStateOf(initialEnv)
    private var configState = mutableStateOf(buildConfiguration(activity.resources.configuration, initialEnv))
    private var contentState = mutableStateOf(initialContent)
    private var contentRevision by mutableStateOf(0)
    private var chromeEnabled: Boolean = initialChrome
    private var closed = false
    private var syntheticInsets: WindowInsetsCompat = buildWindowInsetsCompat(initialEnv)
    private var insetsPendingDispatch: Boolean = true
    private var fallbackLifecycleOwner: SnapshotFallbackLifecycleOwner? = null

    private val wrappedContext = SnapshotContextWrapper(activity, activity.resources)

    /** Outer container attached to the Activity content view and sized explicitly in pixels. */
    val rootContainer: FrameLayout = FrameLayout(wrappedContext).apply {
        clipChildren = false
        clipToPadding = false
        layoutDirection = if (initialEnv.layoutDirection == LayoutDirection.Rtl) {
            View.LAYOUT_DIRECTION_RTL
        } else {
            View.LAYOUT_DIRECTION_LTR
        }
    }

    /** Real Android [ComposeView] hosting the snapshot screen composable. */
    val composeView: ComposeView = ComposeView(wrappedContext).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        setParentCompositionContext(recomposer)
        layoutDirection = rootContainer.layoutDirection
    }

    /** Active [SnapshotEnv] currently provided to the mounted Compose tree. */
    val env: SnapshotEnv
        get() = envState.value

    /** Current virtual timestamp in seconds. */
    val virtualTimeSeconds: Double
        get() = virtualTimeNanos / 1_000_000_000.0

    /** Whether simulated system chrome is overlaid onto captured frames. */
    var chrome: Boolean
        get() = chromeEnabled
        set(value) {
            chromeEnabled = value
        }

    /** Current viewport width in pixels. */
    val widthPx: Int
        get() = envState.value.device.widthPx

    /** Current viewport height in pixels. */
    val heightPx: Int
        get() = envState.value.device.heightPx

    /** Monotonic count of rendered frame captures performed by this host. */
    var renderedFrames: Long = 0L
        private set

    init {
        try {
            ensureViewTreeOwners(rootContainer, activity)
            ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, _ ->
                syntheticInsets
            }
            rootContainer.addView(
                composeView,
                FrameLayout.LayoutParams(initialEnv.device.widthPx, initialEnv.device.heightPx),
            )
            composeView.setContent {
                val activeEnv = envState.value
                val activeConfig = configState.value
                val activeContent = contentState.value
                val revision = contentRevision
                val density = Density(
                    density = activeEnv.device.scale.coerceAtLeast(0.1f),
                    fontScale = activeEnv.fontScale.coerceAtLeast(0.25f),
                )
                val stampedEnv = activeEnv.copy(virtualTimeSeconds = virtualTimeSeconds)
                key(revision) {
                    CompositionLocalProvider(
                        LocalConfiguration provides activeConfig,
                        LocalDensity provides density,
                        LocalLayoutDirection provides activeEnv.layoutDirection,
                        LocalSnapshotEnv provides stampedEnv,
                    ) {
                        activeContent.invoke(stampedEnv)
                    }
                }
            }

            recomposerScope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    recomposer.runRecomposeAndApplyChanges()
                } catch (t: Throwable) {
                    if (t !is CancellationException) {
                        uncaughtError.compareAndSet(null, t)
                    }
                    throw t
                }
            }

            activity.setContentView(rootContainer)
            applyEnvironmentToViews(initialEnv)
            drainAndLayout()
        } catch (t: Throwable) {
            closed = true
            ignoreErrors { composeView.disposeComposition() }
            ignoreErrors { recomposer.cancel() }
            ignoreErrors { frameDispatcher.drain() }
            ignoreErrors { recomposerScope.cancel() }
            ignoreErrors {
                if (managedActivity == null) {
                    (rootContainer.parent as? ViewGroup)?.removeView(rootContainer)
                }
            }
            ignoreErrors { fallbackLifecycleOwner?.destroy() }
            ignoreErrors { managedActivity?.close() }
            throw t
        }
    }

    /**
     * Replaces the mounted screen content and environment, resetting virtual time to
     * [newEnv.virtualTimeSeconds] when [resetClock] is `true`.
     */
    fun mount(
        newEnv: SnapshotEnv,
        chrome: Boolean = this.chromeEnabled,
        resetClock: Boolean = true,
        content: @Composable SnapshotEnv.() -> Unit,
    ) {
        check(!closed) { "AndroidSnapshotHost has already been closed" }
        this.chromeEnabled = chrome
        if (resetClock) {
            virtualTimeNanos = (newEnv.virtualTimeSeconds * 1_000_000_000.0).toLong().coerceAtLeast(0L)
        }
        envState.value = newEnv.copy(virtualTimeSeconds = virtualTimeSeconds)
        configState.value = buildConfiguration(activity.resources.configuration, envState.value)
        contentState.value = content
        contentRevision++
        applyEnvironmentToViews(envState.value)
        drainAndLayout()
    }

    /**
     * Updates the active [SnapshotEnv] in place (preserving mounted state across script events such
     * as `Resize`, `SetTheme`, `SetDevice`, `SetTextScale`, `SetSafeArea`, `SetKeyboardInset`).
     */
    fun updateEnv(newEnv: SnapshotEnv) {
        check(!closed) { "AndroidSnapshotHost has already been closed" }
        val stamped = newEnv.copy(virtualTimeSeconds = virtualTimeSeconds)
        envState.value = stamped
        configState.value = buildConfiguration(activity.resources.configuration, stamped)
        applyEnvironmentToViews(stamped)
        drainAndLayout()
    }

    /**
     * Advances the virtual frame clock by a single frame of [frameDurationNanos] (default ~16.67ms).
     */
    fun advanceFrame(frameDurationNanos: Long = 16_666_667L) {
        check(!closed) { "AndroidSnapshotHost has already been closed" }
        rethrowUncaughtError()
        virtualTimeNanos += frameDurationNanos.coerceAtLeast(1L)
        envState.value = envState.value.copy(virtualTimeSeconds = virtualTimeSeconds)
        frameDispatcher.fireDueDelays(virtualTimeNanos)
        Snapshot.sendApplyNotifications()
        frameDispatcher.drain()
        pumpRobolectricMainLooper()
        frameClock.sendFrame(virtualTimeNanos)
        frameDispatcher.fireDueDelays(virtualTimeNanos)
        frameDispatcher.drain()
        pumpRobolectricMainLooper()
        Snapshot.sendApplyNotifications()
        frameDispatcher.fireDueDelays(virtualTimeNanos)
        frameDispatcher.drain()
        pumpRobolectricMainLooper()
        measureLayoutAndSemantics()
        rethrowUncaughtError()
    }

    /**
     * Advances the virtual clock monotonically forward until reaching [targetSeconds] at [fps].
     */
    fun advanceTo(targetSeconds: Double, fps: Double = 60.0) {
        check(!closed) { "AndroidSnapshotHost has already been closed" }
        require(targetSeconds.isFinite() && targetSeconds >= 0.0) {
            "targetSeconds must be finite and >= 0, got $targetSeconds"
        }
        val safeFps = fps.takeIf { it.isFinite() && it > 0.0 } ?: 60.0
        val stepNanos = max(1L, (1_000_000_000.0 / safeFps).roundToInt().toLong())
        val targetNanos = kotlin.math.round(targetSeconds * 1_000_000_000.0).toLong()
        if (targetNanos <= virtualTimeNanos) {
            drainAndLayout()
            return
        }
        var frames = 0
        while (virtualTimeNanos < targetNanos) {
            if (frames >= 1_000_000) {
                throw IllegalStateException(
                    "AndroidSnapshotHost.advanceTo($targetSeconds, fps=$safeFps) exceeded maxFrames=1000000"
                )
            }
            val remaining = targetNanos - virtualTimeNanos
            val delta = if (remaining <= stepNanos + 1L) remaining else stepNanos
            advanceFrame(delta)
            frames++
        }
    }

    /**
     * Pumps frames until recomposition, layout, pending frame callbacks, and optional [settleReady]
     * predicate stabilize (or [maxDurationSeconds] elapses).
     */
    fun settle(
        fps: Double = 60.0,
        maxDurationSeconds: Double = 2.0,
        settleReady: (() -> Boolean)? = null,
    ): Boolean {
        val safeFps = fps.takeIf { it.isFinite() && it > 0.0 } ?: 60.0
        val stepNanos = max(1L, (1_000_000_000.0 / safeFps).roundToInt().toLong())
        val maxFrames = ceil(maxDurationSeconds.coerceAtLeast(0.05) * safeFps).toInt().coerceIn(2, 60_000)
        var quietFrames = 0
        for (frame in 0 until maxFrames) {
            advanceFrame(stepNanos)
            val ready = settleReady?.invoke() ?: true
            val hasLayout = findAllRootsForTest(rootContainer).any { it.hasPendingMeasureOrLayout() }
            val busy = recomposer.hasPendingWork ||
                frameClock.hasAwaiters ||
                frameDispatcher.hasPending ||
                frameDispatcher.hasDueDelays(virtualTimeNanos) ||
                hasLayout ||
                !ready
            if (!busy) {
                quietFrames++
                if (quietFrames >= 2) {
                    rethrowUncaughtError()
                    return true
                }
            } else {
                quietFrames = 0
            }
        }
        rethrowUncaughtError()
        return false
    }

    /** Flushes pending state snapshots, dispatcher tasks, Robolectric looper work, and layout. */
    fun drainAndLayout() {
        check(!closed) { "AndroidSnapshotHost has already been closed" }
        rethrowUncaughtError()
        var iterations = 0
        while (iterations < 16) {
            frameDispatcher.fireDueDelays(virtualTimeNanos)
            Snapshot.sendApplyNotifications()
            val ran = frameDispatcher.drain()
            pumpRobolectricMainLooper()
            val hasWork = recomposer.hasPendingWork
            if (hasWork && frameClock.hasAwaiters) {
                frameClock.sendFrame(virtualTimeNanos)
                frameDispatcher.fireDueDelays(virtualTimeNanos)
                frameDispatcher.drain()
                pumpRobolectricMainLooper()
            }
            measureLayoutAndSemantics()
            val dispatchedInsets = if (insetsPendingDispatch) {
                dispatchSyntheticInsetsToTree()
            } else {
                false
            }
            rethrowUncaughtError()
            if (!dispatchedInsets && ran == 0 && !recomposer.hasPendingWork && !frameDispatcher.hasDueDelays(virtualTimeNanos)) break
            iterations++
        }
        rethrowUncaughtError()
    }

    /** Returns the primary [RootForTest] mounted inside [composeView], if composed. */
    fun findPrimaryRootForTest(): RootForTest? = findRootForTest(rootContainer)

    /** Returns all [SemanticsOwner] instances attached under [rootContainer]. */
    fun semanticsOwners(): List<SemanticsOwner> = findAllSemanticsOwners(rootContainer)

    /** Captures the live merged/unmerged Compose semantics tree snapshot. */
    fun captureSemantics(): SemanticsTreeSnapshot {
        measureLayoutAndSemantics()
        val activeEnv = envState.value.copy(virtualTimeSeconds = virtualTimeSeconds)
        return captureSemanticsTree(
            owners = semanticsOwners(),
            env = activeEnv,
            viewportPx = IntSize(widthPx, heightPx),
        )
    }

    /**
     * Renders [rootContainer] into a crisp RGBA8888 [RgbaImage], optionally applying simulated
     * system chrome and collecting any chrome warnings.
     */
    fun captureFrame(applyChrome: Boolean = this.chromeEnabled): Pair<RgbaImage, List<String>> {
        check(!closed) { "AndroidSnapshotHost has already been closed" }
        rethrowUncaughtError()
        measureLayoutAndSemantics()
        rethrowUncaughtError()

        val w = widthPx.coerceAtLeast(1)
        val h = heightPx.coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val raw = try {
            bitmap.eraseColor(Color.TRANSPARENT)
            val canvas = Canvas(bitmap)
            rootContainer.draw(canvas)
            bitmapToRgbaImage(bitmap)
        } finally {
            bitmap.recycle()
        }
        renderedFrames++

        return if (applyChrome) {
            SystemChromePainter.withChrome(raw, envState.value.device, envState.value.isDark)
        } else {
            raw to emptyList()
        }
    }

    private fun rethrowUncaughtError() {
        uncaughtError.get()?.let { throw it }
    }

    private fun applyEnvironmentToViews(activeEnv: SnapshotEnv) {
        val wPx = activeEnv.device.widthPx.coerceAtLeast(1)
        val hPx = activeEnv.device.heightPx.coerceAtLeast(1)
        val dir = if (activeEnv.layoutDirection == LayoutDirection.Rtl) {
            View.LAYOUT_DIRECTION_RTL
        } else {
            View.LAYOUT_DIRECTION_LTR
        }

        val config = configState.value
        val metrics = DisplayMetrics().apply {
            setTo(activity.resources.displayMetrics)
            density = activeEnv.device.scale.coerceAtLeast(0.1f)
            densityDpi = config.densityDpi
            @Suppress("DEPRECATION")
            scaledDensity = density * activeEnv.fontScale.coerceAtLeast(0.25f)
            widthPixels = wPx
            heightPixels = hPx
        }
        wrappedContext.updateConfigurationAndMetrics(config, metrics)

        rootContainer.layoutDirection = dir
        composeView.layoutDirection = dir
        val lp = composeView.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(wPx, hPx)
        lp.width = wPx
        lp.height = hPx
        composeView.layoutParams = lp

        syntheticInsets = buildWindowInsetsCompat(activeEnv)
        insetsPendingDispatch = true
        composeView.dispatchConfigurationChanged(config)
    }

    private fun dispatchSyntheticInsetsToTree(): Boolean {
        val roots = findAllRootsForTest(rootContainer)
        if (roots.isEmpty()) return false
        insetsPendingDispatch = false
        for (root in roots) {
            val rootView = root as? View ?: continue
            ViewCompat.dispatchApplyWindowInsets(rootView, syntheticInsets)
        }
        return true
    }

    private fun measureLayoutAndSemantics() {
        val wPx = widthPx.coerceAtLeast(1)
        val hPx = heightPx.coerceAtLeast(1)
        val wSpec = MeasureSpec.makeMeasureSpec(wPx, MeasureSpec.EXACTLY)
        val hSpec = MeasureSpec.makeMeasureSpec(hPx, MeasureSpec.EXACTLY)
        rootContainer.measure(wSpec, hSpec)
        rootContainer.layout(0, 0, wPx, hPx)
        for (root in findAllRootsForTest(rootContainer)) {
            root.measureAndLayoutForTest()
        }
    }

    private fun ensureViewTreeOwners(view: View, hostActivity: Activity) {
        val needsLifecycle = view.findViewTreeLifecycleOwner() == null && hostActivity !is LifecycleOwner
        val needsSavedState = view.findViewTreeSavedStateRegistryOwner() == null && hostActivity !is SavedStateRegistryOwner
        if (needsLifecycle || needsSavedState) {
            val owner = SnapshotFallbackLifecycleOwner().also {
                it.initialize()
                fallbackLifecycleOwner = it
            }
            if (needsLifecycle) {
                view.setViewTreeLifecycleOwner(owner)
            }
            if (needsSavedState) {
                view.setViewTreeSavedStateRegistryOwner(owner)
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        ignoreErrors { composeView.disposeComposition() }
        ignoreErrors { recomposer.cancel() }
        ignoreErrors { frameDispatcher.drain() }
        ignoreErrors { recomposerScope.cancel() }
        ignoreErrors { frameDispatcher.drain() }
        ignoreErrors {
            if (managedActivity == null) {
                (rootContainer.parent as? ViewGroup)?.removeView(rootContainer)
            }
        }
        ignoreErrors { fallbackLifecycleOwner?.destroy() }
        ignoreErrors { managedActivity?.close() }
    }
}

private fun RootForTest.hasPendingMeasureOrLayout(): Boolean {
    return try {
        val getter = javaClass.methods.firstOrNull {
            (it.name == "getHasPendingMeasureOrLayout" || it.name.startsWith("getHasPendingMeasureOrLayout$")) &&
                it.parameterTypes.isEmpty()
        }
        (getter?.invoke(this) as? Boolean) ?: false
    } catch (_: Exception) {
        false
    }
}

internal fun findAllRootsForTest(view: View): List<RootForTest> {
    val result = ArrayList<RootForTest>()
    fun walk(v: View) {
        if (v is RootForTest) {
            result.add(v)
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                walk(v.getChildAt(i))
            }
        }
    }
    walk(view)
    return result
}

internal fun findRootForTest(view: View): RootForTest? {
    if (view is RootForTest) return view
    if (view is ViewGroup) {
        for (i in 0 until view.childCount) {
            findRootForTest(view.getChildAt(i))?.let { return it }
        }
    }
    return null
}

internal fun findAllSemanticsOwners(view: View): List<SemanticsOwner> {
    val result = ArrayList<SemanticsOwner>()
    fun walk(v: View) {
        if (v is RootForTest) {
            result.add(v.semanticsOwner)
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                walk(v.getChildAt(i))
            }
        }
    }
    walk(view)
    return result
}

internal fun buildConfiguration(base: Configuration, env: SnapshotEnv): Configuration {
    val config = Configuration(base)
    val scale = env.device.scale.takeIf { it.isFinite() && it > 0f } ?: 1f
    val widthDp = env.device.widthDp.roundToInt().coerceAtLeast(1)
    val heightDp = env.device.heightDp.roundToInt().coerceAtLeast(1)

    config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
        if (env.isDark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
    config.fontScale = env.fontScale.coerceAtLeast(0.25f)
    config.densityDpi = (scale * 160f).roundToInt().coerceAtLeast(120)
    config.screenWidthDp = widthDp
    config.screenHeightDp = heightDp
    config.smallestScreenWidthDp = minOf(widthDp, heightDp)
    config.orientation = if (widthDp > heightDp) {
        Configuration.ORIENTATION_LANDSCAPE
    } else {
        Configuration.ORIENTATION_PORTRAIT
    }

    val localeTag = env.locale?.trim()?.takeIf { it.isNotEmpty() }
    if (localeTag != null) {
        val locale = Locale.forLanguageTag(localeTag)
        config.setLocales(LocaleList(locale))
        config.setLayoutDirection(locale)
    } else {
        config.setLayoutDirection(
            if (env.layoutDirection == LayoutDirection.Rtl) Locale.forLanguageTag("ar") else Locale.US
        )
    }

    // Explicitly enforce requested layoutDirection even when locale has the opposite script direction.
    val layoutDirBits = if (env.layoutDirection == LayoutDirection.Rtl) {
        Configuration.SCREENLAYOUT_LAYOUTDIR_RTL
    } else {
        Configuration.SCREENLAYOUT_LAYOUTDIR_LTR
    }
    config.screenLayout = (config.screenLayout and Configuration.SCREENLAYOUT_LAYOUTDIR_MASK.inv()) or layoutDirBits
    return config
}

private fun buildWindowInsetsCompat(env: SnapshotEnv): WindowInsetsCompat {
    val scale = env.device.scale.takeIf { it.isFinite() && it > 0f } ?: 1f
    val topPx = (env.safeArea.top.coerceAtLeast(0f) * scale).roundToInt()
    val rightPx = (env.safeArea.right.coerceAtLeast(0f) * scale).roundToInt()
    val bottomPx = (env.safeArea.bottom.coerceAtLeast(0f) * scale).roundToInt()
    val leftPx = (env.safeArea.left.coerceAtLeast(0f) * scale).roundToInt()
    val imePx = (env.keyboardInsetDp.coerceAtLeast(0f) * scale).roundToInt()

    val statusBarInsets = Insets.of(0, topPx, 0, 0)
    val navBarInsets = Insets.of(leftPx, 0, rightPx, bottomPx)
    val imeInsets = Insets.of(0, 0, 0, imePx)
    val builder = WindowInsetsCompat.Builder()
        .setInsets(WindowInsetsCompat.Type.statusBars(), statusBarInsets)
        .setInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars(), statusBarInsets)
        .setInsets(WindowInsetsCompat.Type.navigationBars(), navBarInsets)
        .setInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars(), navBarInsets)
        .setInsets(WindowInsetsCompat.Type.ime(), imeInsets)
        .setVisible(WindowInsetsCompat.Type.statusBars(), topPx > 0)
        .setVisible(WindowInsetsCompat.Type.navigationBars(), leftPx > 0 || rightPx > 0 || bottomPx > 0)
        .setVisible(WindowInsetsCompat.Type.ime(), imePx > 0)

    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
        @Suppress("DEPRECATION")
        builder.setSystemWindowInsets(Insets.of(leftPx, topPx, rightPx, maxOf(bottomPx, imePx)))
        @Suppress("DEPRECATION")
        builder.setStableInsets(Insets.of(leftPx, topPx, rightPx, bottomPx))
    }

    val isMobileChrome = env.device.chromeStyle == ChromeStyle.Android ||
        env.device.chromeStyle == ChromeStyle.Ios
    if (isMobileChrome && (topPx > 0 || leftPx > 0 || rightPx > 0)) {
        val wPx = env.device.widthPx.coerceAtLeast(1)
        val hPx = env.device.heightPx.coerceAtLeast(1)
        val boundingRects = ArrayList<Rect>(3)
        if (topPx > 0) {
            val cw = (64f * scale).roundToInt().coerceIn(1, wPx)
            val cx = ((wPx - cw) / 2).coerceAtLeast(0)
            boundingRects.add(Rect(cx, 0, cx + cw, topPx))
        }
        if (leftPx > 0) {
            val ch = (64f * scale).roundToInt().coerceIn(1, hPx)
            val cy = ((hPx - ch) / 2).coerceAtLeast(0)
            boundingRects.add(Rect(0, cy, leftPx, cy + ch))
        }
        if (rightPx > 0) {
            val ch = (64f * scale).roundToInt().coerceIn(1, hPx)
            val cy = ((hPx - ch) / 2).coerceAtLeast(0)
            boundingRects.add(Rect((wPx - rightPx).coerceAtLeast(0), cy, wPx, cy + ch))
        }
        builder.setDisplayCutout(
            DisplayCutoutCompat(Rect(leftPx, topPx, rightPx, 0), boundingRects)
        )
    }

    return builder.build()
}

/**
 * Wraps the host [Activity] so `baseContext` stays an unbroken [Activity] chain (preserving
 * `LocalActivity`, `OnBackPressedDispatcherOwner`, etc.) while exposing isolated [Resources]
 * reflecting the snapshot's [Configuration] and [DisplayMetrics].
 */
private class SnapshotContextWrapper(
    private val hostActivity: Activity,
    private var overrideResources: Resources,
) : ContextWrapper(hostActivity) {
    private var overrideTheme: Resources.Theme? = null

    fun updateConfigurationAndMetrics(configuration: Configuration, metrics: DisplayMetrics) {
        overrideResources = hostActivity.createConfigurationContext(configuration).resources.also { res ->
            res.displayMetrics.setTo(metrics)
        }
        overrideTheme = null
    }

    override fun getResources(): Resources = overrideResources

    override fun getAssets(): AssetManager = overrideResources.assets

    override fun getTheme(): Resources.Theme {
        return overrideTheme ?: overrideResources.newTheme().apply {
            setTo(hostActivity.theme)
            overrideTheme = this
        }
    }
}

@OptIn(InternalCoroutinesApi::class, ExperimentalCoroutinesApi::class)
private class SnapshotFrameDispatcher(
    private val currentTimeNanos: () -> Long,
) : CoroutineDispatcher(), Delay {
    private class DelayedEntry(
        val deadlineNanos: Long,
        val sequence: Long,
        val continuation: CancellableContinuation<Unit>?,
        val timeoutBlock: Runnable?,
        var cancelled: Boolean = false,
    )

    private val queue = ArrayDeque<Runnable>()
    private val delayedEntries = ArrayList<DelayedEntry>()
    private var nextSequence = 0L

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        synchronized(queue) {
            queue.addLast(block)
        }
    }

    override fun scheduleResumeAfterDelay(
        timeMillis: Long,
        continuation: CancellableContinuation<Unit>,
    ) {
        if (timeMillis <= 0L) {
            synchronized(queue) {
                queue.addLast(Runnable {
                    if (continuation.isActive) {
                        with(continuation) { resumeUndispatched(Unit) }
                    }
                })
            }
            return
        }
        val entry = synchronized(queue) {
            DelayedEntry(
                deadlineNanos = saturatingAddMillisToNanos(currentTimeNanos(), timeMillis),
                sequence = nextSequence++,
                continuation = continuation,
                timeoutBlock = null,
            ).also { delayedEntries.add(it) }
        }
        continuation.invokeOnCancellation {
            synchronized(queue) { entry.cancelled = true }
        }
    }

    override fun invokeOnTimeout(
        timeMillis: Long,
        block: Runnable,
        context: CoroutineContext,
    ): DisposableHandle {
        if (timeMillis <= 0L) {
            synchronized(queue) { queue.addLast(block) }
            return DisposableHandle {}
        }
        val entry = synchronized(queue) {
            DelayedEntry(
                deadlineNanos = saturatingAddMillisToNanos(currentTimeNanos(), timeMillis),
                sequence = nextSequence++,
                continuation = null,
                timeoutBlock = block,
            ).also { delayedEntries.add(it) }
        }
        return DisposableHandle {
            synchronized(queue) { entry.cancelled = true }
        }
    }

    val hasPending: Boolean
        get() = synchronized(queue) { queue.isNotEmpty() }

    fun hasDueDelays(nowNanos: Long): Boolean =
        synchronized(queue) {
            delayedEntries.any { !it.cancelled && it.deadlineNanos <= nowNanos }
        }

    fun fireDueDelays(nowNanos: Long) {
        val due = synchronized(queue) {
            if (delayedEntries.isEmpty()) return
            delayedEntries.removeAll { it.cancelled }
            val ready = ArrayList<DelayedEntry>()
            val iter = delayedEntries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.deadlineNanos <= nowNanos) {
                    ready.add(entry)
                    iter.remove()
                }
            }
            ready
        }
        if (due.isEmpty()) return
        due.sortWith(compareBy<DelayedEntry> { it.deadlineNanos }.thenBy { it.sequence })
        synchronized(queue) {
            for (entry in due) {
                if (entry.cancelled) continue
                val cont = entry.continuation
                if (cont != null) {
                    if (cont.isActive) {
                        queue.addLast(Runnable {
                            if (cont.isActive) {
                                with(cont) { resumeUndispatched(Unit) }
                            }
                        })
                    }
                } else {
                    entry.timeoutBlock?.let { queue.addLast(it) }
                }
            }
        }
    }

    fun drain(maxTasks: Int = 8_192): Int {
        var executed = 0
        while (executed < maxTasks) {
            val task = synchronized(queue) {
                if (queue.isEmpty()) return executed
                queue.removeFirst()
            }
            executed++
            task.run()
        }
        return executed
    }

    private fun saturatingAddMillisToNanos(baseNanos: Long, millis: Long): Long {
        val maxMillis = (Long.MAX_VALUE - baseNanos.coerceAtLeast(0L)) / 1_000_000L
        return if (millis >= maxMillis) Long.MAX_VALUE else baseNanos + millis * 1_000_000L
    }
}

private class VirtualAndroidFrameClock : MonotonicFrameClock {
    private class FrameAwaiter<R>(
        val onFrame: (frameTimeNanos: Long) -> R,
        val continuation: kotlinx.coroutines.CancellableContinuation<R>,
    ) {
        fun resumeWithFrame(frameTimeNanos: Long) {
            if (!continuation.isActive) return
            val result = runCatching { onFrame(frameTimeNanos) }
            continuation.resumeWith(result)
        }
    }

    private val awaiters = ArrayList<FrameAwaiter<*>>()

    val hasAwaiters: Boolean
        get() = synchronized(awaiters) { awaiters.isNotEmpty() }

    override suspend fun <R> withFrameNanos(onFrame: (frameTimeNanos: Long) -> R): R =
        suspendCancellableCoroutine { cont ->
            val awaiter = FrameAwaiter(onFrame, cont)
            synchronized(awaiters) {
                awaiters.add(awaiter)
            }
            cont.invokeOnCancellation {
                synchronized(awaiters) {
                    awaiters.remove(awaiter)
                }
            }
        }

    fun sendFrame(frameTimeNanos: Long) {
        val batch = synchronized(awaiters) {
            if (awaiters.isEmpty()) return
            awaiters.toList().also { awaiters.clear() }
        }
        for (awaiter in batch) {
            awaiter.resumeWithFrame(frameTimeNanos)
        }
    }
}

private class SnapshotFallbackLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle
        get() = registry

    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateController.savedStateRegistry

    fun initialize() {
        savedStateController.performAttach()
        savedStateController.performRestore(null)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    fun destroy() {
        registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
    }
}

private val robolectricIdleMethod: Method? by lazy {
    try {
        val shadowLooper = Class.forName("org.robolectric.shadows.ShadowLooper")
        shadowLooper.methods.firstOrNull { it.name == "idleMainLooper" && it.parameterTypes.isEmpty() }
    } catch (_: Throwable) {
        null
    }
}

private val robolectricPresent: Boolean by lazy {
    try {
        Class.forName("org.robolectric.Robolectric")
        true
    } catch (_: Throwable) {
        false
    }
}

internal fun isRunningOnRobolectric(): Boolean = robolectricPresent

internal fun pumpRobolectricMainLooper() {
    val idle = robolectricIdleMethod ?: return
    ignoreErrors { idle.invoke(null) }
}
