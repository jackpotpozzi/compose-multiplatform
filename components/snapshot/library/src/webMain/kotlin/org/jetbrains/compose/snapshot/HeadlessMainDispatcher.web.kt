package org.jetbrains.compose.snapshot

import kotlinx.coroutines.MainCoroutineDispatcher

internal actual fun platformInstallHeadlessMainDispatcher(dispatcher: MainCoroutineDispatcher) = Unit

internal actual class SnapshotLock {
    actual fun lock() = Unit
    actual fun unlock() = Unit
}
