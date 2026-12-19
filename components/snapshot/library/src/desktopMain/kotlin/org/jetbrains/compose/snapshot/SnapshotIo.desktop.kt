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

import java.io.File
import java.nio.charset.StandardCharsets

actual object SnapshotIo {
    actual fun readTextFile(path: String): String {
        return File(path).readText(StandardCharsets.UTF_8)
    }

    actual fun readBytesFile(path: String): ByteArray {
        return File(path).readBytes()
    }

    actual fun readStdinText(): String {
        return System.`in`.bufferedReader(StandardCharsets.UTF_8).readText()
    }

    actual fun writeTextFile(path: String, content: String) {
        ensureParentDirs(path)
        File(path).writeText(content, StandardCharsets.UTF_8)
    }

    actual fun writeBytesFile(path: String, bytes: ByteArray) {
        ensureParentDirs(path)
        File(path).writeBytes(bytes)
    }

    actual fun fileExists(path: String): Boolean {
        return File(path).exists()
    }

    actual fun ensureParentDirs(path: String) {
        val parent = File(path).absoluteFile.parentFile ?: return
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IllegalStateException("Failed to create parent directory: ${parent.absolutePath}")
        }
    }

    actual fun mkdirs(path: String) {
        if (path.isBlank()) return
        val dir = File(path)
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw IllegalStateException("Failed to create directory: ${dir.absolutePath}")
        }
    }

    actual fun getEnv(name: String): String? {
        return System.getenv(name)
    }

    actual fun monotonicTimeNanos(): Long {
        return System.nanoTime()
    }

    actual fun printStdout(text: String) {
        print(text)
        System.out.flush()
    }

    actual fun printStderr(text: String) {
        System.err.print(text)
        System.err.flush()
    }

    actual fun encodePng(image: RgbaImage): ByteArray {
        return encodeRgbaToPngSkiko(image)
    }

    actual fun decodePng(bytes: ByteArray): RgbaImage {
        return decodePngToRgbaSkiko(bytes)
    }
}
