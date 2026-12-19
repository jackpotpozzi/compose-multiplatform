package org.jetbrains.compose.snapshot

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainCoroutineDispatcher
import platform.windows.SwitchToThread

@Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
internal actual fun platformInstallHeadlessMainDispatcher(dispatcher: MainCoroutineDispatcher) {
    val hasWorkingMain = try {
        val current = Dispatchers.Main
        current.isDispatchNeeded(EmptyCoroutineContext)
        true
    } catch (_: Throwable) {
        false
    }
    if (!hasWorkingMain) {
        try {
            Dispatchers.injectMain(dispatcher)
        } catch (_: Throwable) {
            // Best-effort: ignore if runtime already locked Dispatchers.Main.
        }
    }
}

@OptIn(ExperimentalAtomicApi::class)
internal actual class SnapshotLock {
    private val locked = AtomicInt(0)

    actual fun lock() {
        var spins = 0
        while (!locked.compareAndSet(0, 1)) {
            spins++
            if (spins >= 64) {
                SwitchToThread()
                spins = 0
            }
        }
    }

    actual fun unlock() {
        locked.store(0)
    }
}
