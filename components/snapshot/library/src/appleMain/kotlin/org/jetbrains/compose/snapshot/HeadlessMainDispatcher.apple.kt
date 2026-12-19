package org.jetbrains.compose.snapshot

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.MainCoroutineDispatcher
import platform.posix.sched_yield

internal actual fun platformInstallHeadlessMainDispatcher(dispatcher: MainCoroutineDispatcher) = Unit

@OptIn(ExperimentalAtomicApi::class)
internal actual class SnapshotLock {
    private val locked = AtomicInt(0)

    actual fun lock() {
        var spins = 0
        while (!locked.compareAndSet(0, 1)) {
            spins++
            if (spins >= 64) {
                sched_yield()
                spins = 0
            }
        }
    }

    actual fun unlock() {
        locked.store(0)
    }
}
