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

import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.Runnable

internal expect fun platformInstallHeadlessMainDispatcher(dispatcher: MainCoroutineDispatcher)

internal expect class SnapshotLock() {
    fun lock()
    fun unlock()
}

internal inline fun <T> SnapshotLock.withLock(block: () -> T): T {
    lock()
    try {
        return block()
    } finally {
        unlock()
    }
}

/**
 * Process-scoped swappable [MainCoroutineDispatcher] for Kotlin/Native headless snapshots.
 *
 * On native desktop targets (`mingwX64`, `linuxX64`), `Dispatchers.Main` is normally injected
 * only when `application {}` opens an OS event loop. Real Compose applications (for example
 * stores or session objects created during headless `setup` or composition) frequently access
 * `Dispatchers.Main` eagerly. Installing this swappable dispatcher once before headless capture
 * routes `Dispatchers.Main`, `Dispatchers.Main.immediate`, and `delay(...)` deterministically
 * onto the active [HeadlessCoroutineDispatcher].
 */
@OptIn(InternalCoroutinesApi::class)
internal object HeadlessMainDispatcher {
    internal class BindingToken internal constructor(
        internal val delegate: HeadlessCoroutineDispatcher,
    )

    private val lock = SnapshotLock()

    @Volatile
    private var installed: Boolean = false

    private val tokenStack = ArrayDeque<BindingToken>()
    private val mainDispatcher = SwappableMainDispatcher()

    internal val activeDelegate: HeadlessCoroutineDispatcher?
        get() = mainDispatcher.delegate

    fun ensureInstalled() {
        lock.withLock {
            if (installed) return
            platformInstallHeadlessMainDispatcher(mainDispatcher)
            installed = true
        }
    }

    fun bind(delegate: HeadlessCoroutineDispatcher): BindingToken {
        return lock.withLock {
            if (!installed) {
                platformInstallHeadlessMainDispatcher(mainDispatcher)
                installed = true
            }
            val token = BindingToken(delegate)
            tokenStack.addLast(token)
            mainDispatcher.delegate = delegate
            token
        }
    }

    fun unbind(token: BindingToken) {
        lock.withLock {
            if (tokenStack.remove(token)) {
                mainDispatcher.delegate = tokenStack.lastOrNull()?.delegate
            }
        }
    }

    private class SwappableMainDispatcher : MainCoroutineDispatcher(), Delay {
        @Volatile
        var delegate: HeadlessCoroutineDispatcher? = null

        private val immediateDispatcher: MainCoroutineDispatcher = object : MainCoroutineDispatcher(), Delay {
            override val immediate: MainCoroutineDispatcher get() = this

            override fun isDispatchNeeded(context: CoroutineContext): Boolean = false

            override fun dispatch(context: CoroutineContext, block: Runnable) {
                this@SwappableMainDispatcher.dispatch(context, block)
            }

            override fun scheduleResumeAfterDelay(
                timeMillis: Long,
                continuation: CancellableContinuation<Unit>,
            ) {
                this@SwappableMainDispatcher.scheduleResumeAfterDelay(timeMillis, continuation)
            }

            override fun invokeOnTimeout(
                timeMillis: Long,
                block: Runnable,
                context: CoroutineContext,
            ): DisposableHandle =
                this@SwappableMainDispatcher.invokeOnTimeout(timeMillis, block, context)

            override fun toString(): String = "HeadlessMainDispatcher.immediate"
        }

        override val immediate: MainCoroutineDispatcher get() = immediateDispatcher

        override fun isDispatchNeeded(context: CoroutineContext): Boolean =
            delegate?.isDispatchNeeded(context) ?: true

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val target = delegate
            if (target != null) {
                target.dispatch(context, block)
            } else {
                Dispatchers.Default.dispatch(context, block)
            }
        }

        override fun scheduleResumeAfterDelay(
            timeMillis: Long,
            continuation: CancellableContinuation<Unit>,
        ) {
            val target = delegate
            if (target != null) {
                target.scheduleResumeAfterDelay(timeMillis, continuation)
            } else {
                val delayFallback = Dispatchers.Default as? Delay
                if (delayFallback != null) {
                    delayFallback.scheduleResumeAfterDelay(timeMillis, continuation)
                } else if (continuation.isActive) {
                    continuation.resumeWith(Result.success(Unit))
                }
            }
        }

        override fun invokeOnTimeout(
            timeMillis: Long,
            block: Runnable,
            context: CoroutineContext,
        ): DisposableHandle {
            val target = delegate
            return if (target != null) {
                target.invokeOnTimeout(timeMillis, block, context)
            } else {
                (Dispatchers.Default as? Delay)?.invokeOnTimeout(timeMillis, block, context)
                    ?: DisposableHandle {}
            }
        }

        override fun toString(): String = "HeadlessMainDispatcher"
    }
}
