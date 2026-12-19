package org.jetbrains.compose.snapshot

import java.util.concurrent.locks.ReentrantLock
import kotlinx.coroutines.MainCoroutineDispatcher

internal actual fun platformInstallHeadlessMainDispatcher(dispatcher: MainCoroutineDispatcher) = Unit

internal actual class SnapshotLock {
    private val delegate = ReentrantLock()

    actual fun lock() {
        delegate.lock()
    }

    actual fun unlock() {
        delegate.unlock()
    }
}
