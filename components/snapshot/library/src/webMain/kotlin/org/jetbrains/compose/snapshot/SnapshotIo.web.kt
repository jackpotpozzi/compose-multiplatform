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

import kotlin.time.TimeSource

/**
 * Web (`js` / `wasmJs`) implementation of [SnapshotIo] backed by an in-memory virtual file map
 * because browser sandboxes have no direct synchronous local filesystem access.
 */
actual object SnapshotIo {
    private val timeOrigin = TimeSource.Monotonic.markNow()
    private val virtualFiles = LinkedHashMap<String, ByteArray>()
    private val virtualDirs = LinkedHashSet<String>()

    actual fun readTextFile(path: String): String {
        return readBytesFile(path).decodeToString()
    }

    actual fun readBytesFile(path: String): ByteArray {
        val normalized = normalizePath(path)
        return virtualFiles[normalized]?.copyOf()
            ?: throw IllegalStateException("File not found in web virtual FS: $path")
    }

    actual fun readStdinText(): String {
        return ""
    }

    actual fun writeTextFile(path: String, content: String) {
        writeBytesFile(path, content.encodeToByteArray())
    }

    actual fun writeBytesFile(path: String, bytes: ByteArray) {
        ensureParentDirs(path)
        virtualFiles[normalizePath(path)] = bytes.copyOf()
    }

    actual fun fileExists(path: String): Boolean {
        val normalized = normalizePath(path)
        return normalized in virtualFiles || normalized in virtualDirs
    }

    actual fun ensureParentDirs(path: String) {
        val normalized = normalizePath(path)
        val lastSlash = normalized.lastIndexOf('/')
        if (lastSlash > 0) {
            mkdirs(normalized.substring(0, lastSlash))
        }
    }

    actual fun mkdirs(path: String) {
        val normalized = normalizePath(path).trimEnd('/')
        if (normalized.isEmpty()) return
        val current = StringBuilder()
        var startIndex = 0
        if (normalized.startsWith('/')) {
            current.append('/')
            startIndex = 1
        } else if (normalized.length >= 2 && normalized[1] == ':') {
            current.append(normalized, 0, 2)
            startIndex = 2
            if (startIndex < normalized.length && normalized[startIndex] == '/') {
                current.append('/')
                startIndex++
            }
        }
        val segments = normalized.substring(startIndex).split('/').filter { it.isNotEmpty() }
        for (segment in segments) {
            if (current.isNotEmpty() && current[current.length - 1] != '/') {
                current.append('/')
            }
            current.append(segment)
            virtualDirs.add(current.toString())
        }
    }

    actual fun getEnv(name: String): String? = null

    actual fun monotonicTimeNanos(): Long {
        return timeOrigin.elapsedNow().inWholeNanoseconds
    }

    actual fun printStdout(text: String) {
        print(text)
    }

    actual fun printStderr(text: String) {
        print(text)
    }

    actual fun encodePng(image: RgbaImage): ByteArray {
        return encodeRgbaToPngSkiko(image)
    }

    actual fun decodePng(bytes: ByteArray): RgbaImage {
        return decodePngToRgbaSkiko(bytes)
    }

    private fun normalizePath(path: String): String = path.replace('\\', '/')
}
