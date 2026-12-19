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

@file:OptIn(ExperimentalForeignApi::class)

package org.jetbrains.compose.snapshot

import kotlin.time.TimeSource
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKStringFromUtf16
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.wcstr
import platform.posix.FILE
import platform.posix._wfopen
import platform.posix.fclose
import platform.posix.ferror
import platform.posix.fflush
import platform.posix.fread
import platform.posix.fwrite
import platform.posix.memcpy
import platform.posix.stderr
import platform.posix.stdin
import platform.posix.stdout
import platform.windows.CreateDirectoryW
import platform.windows.ERROR_ALREADY_EXISTS
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.GetEnvironmentVariableW
import platform.windows.GetFileAttributesW
import platform.windows.GetLastError
import platform.windows.INVALID_FILE_ATTRIBUTES
import platform.windows.WCHARVar

actual object SnapshotIo {
    private val timeOrigin = TimeSource.Monotonic.markNow()

    actual fun readTextFile(path: String): String {
        return readBytesFile(path).decodeToString()
    }

    actual fun readBytesFile(path: String): ByteArray {
        val file = memScoped {
            _wfopen(path.wcstr.ptr, "rb".wcstr.ptr)
        } ?: throw IllegalStateException("Failed to open file for reading: $path")
        return try {
            readAllFromFile(file)
        } finally {
            fclose(file)
        }
    }

    actual fun readStdinText(): String {
        val stream = stdin ?: return ""
        return readAllFromFile(stream).decodeToString()
    }

    actual fun writeTextFile(path: String, content: String) {
        writeBytesFile(path, content.encodeToByteArray())
    }

    actual fun writeBytesFile(path: String, bytes: ByteArray) {
        ensureParentDirs(path)
        val file = memScoped {
            _wfopen(path.wcstr.ptr, "wb".wcstr.ptr)
        } ?: throw IllegalStateException("Failed to open file for writing: $path")
        var writeError: Throwable? = null
        try {
            if (bytes.isNotEmpty()) {
                val written = bytes.usePinned { pinned ->
                    fwrite(pinned.addressOf(0), 1uL, bytes.size.toULong(), file)
                }
                check(written == bytes.size.toULong()) {
                    "Short write to '$path': wrote $written of ${bytes.size} bytes"
                }
            }
            check(fflush(file) == 0) {
                "Failed to flush '$path'"
            }
        } catch (t: Throwable) {
            writeError = t
            throw t
        } finally {
            val closeRc = fclose(file)
            if (writeError == null && closeRc != 0) {
                throw IllegalStateException("Failed to close '$path' (fclose returned $closeRc)")
            }
        }
    }

    actual fun fileExists(path: String): Boolean {
        if (path.isBlank()) return false
        return memScoped {
            GetFileAttributesW(path.wcstr.ptr) != INVALID_FILE_ATTRIBUTES
        }
    }

    actual fun ensureParentDirs(path: String) {
        val normalized = path.replace('\\', '/')
        val lastSlash = normalized.lastIndexOf('/')
        if (lastSlash <= 0) return
        val parent = normalized.substring(0, lastSlash)
        if (parent.length == 2 && parent[1] == ':') return
        if (parent.length == 6 && parent.startsWith("//?/") && parent[5] == ':') return
        mkdirs(parent)
    }

    actual fun mkdirs(path: String) {
        val normalized = path.replace('\\', '/')
        if (normalized.isEmpty()) return
        val cleaned = normalized.trimEnd('/')
        if (cleaned.isEmpty() || (cleaned.length == 2 && cleaned[1] == ':')) return
        if (cleaned.length == 6 && cleaned.startsWith("//?/") && cleaned[5] == ':') return
        if (isDirectory(cleaned)) return

        var startIndex = 0
        val prefix = StringBuilder()
        if (cleaned.startsWith("//?/UNC/", ignoreCase = true)) {
            // Extended-length UNC path: //?/UNC/server/share/...
            val serverEnd = cleaned.indexOf('/', 8)
            if (serverEnd < 0) return
            val shareEnd = cleaned.indexOf('/', serverEnd + 1)
            if (shareEnd < 0) return
            prefix.append(cleaned, 0, shareEnd)
            startIndex = shareEnd
        } else if (cleaned.startsWith("//?/") && cleaned.length >= 6 && cleaned[5] == ':') {
            // Extended-length drive path: //?/C:/...
            prefix.append(cleaned, 0, 6)
            startIndex = 6
            if (startIndex < cleaned.length && cleaned[startIndex] == '/') {
                prefix.append('/')
                startIndex++
            }
        } else if (cleaned.length >= 2 && cleaned[1] == ':') {
            prefix.append(cleaned, 0, 2)
            startIndex = 2
            if (startIndex < cleaned.length && cleaned[startIndex] == '/') {
                prefix.append('/')
                startIndex++
            }
        } else if (cleaned.startsWith("//")) {
            // UNC path: //server/share/...
            val serverEnd = cleaned.indexOf('/', 2)
            if (serverEnd < 0) return
            val shareEnd = cleaned.indexOf('/', serverEnd + 1)
            if (shareEnd < 0) return
            prefix.append(cleaned, 0, shareEnd)
            startIndex = shareEnd
        } else if (cleaned.startsWith('/')) {
            prefix.append('/')
            startIndex = 1
        }

        val current = StringBuilder(prefix.toString())
        val segments = cleaned.substring(startIndex).split('/').filter { it.isNotEmpty() }
        for (segment in segments) {
            if (current.isNotEmpty() && current[current.length - 1] != '/') {
                current.append('/')
            }
            current.append(segment)
            val candidate = current.toString()
            if (isDirectory(candidate)) continue
            val created = memScoped {
                CreateDirectoryW(candidate.replace('/', '\\').wcstr.ptr, null) != 0
            }
            if (!created) {
                val err = GetLastError()
                if (err != ERROR_ALREADY_EXISTS.toUInt() || !isDirectory(candidate)) {
                    throw IllegalStateException("Failed to create directory '$candidate' (Win32 error $err)")
                }
            }
        }
    }

    actual fun getEnv(name: String): String? = memScoped {
        val nameW = name.wcstr.ptr
        var cap = GetEnvironmentVariableW(nameW, null, 0u)
        if (cap == 0u) return null
        repeat(8) {
            if (cap > (Int.MAX_VALUE / 2).toUInt()) return null
            val buf = allocArray<WCHARVar>(cap.toInt())
            val written = GetEnvironmentVariableW(nameW, buf, cap)
            if (written == 0u) return null
            if (written < cap) return buf.toKStringFromUtf16()
            cap = written
        }
        null
    }

    actual fun monotonicTimeNanos(): Long {
        return timeOrigin.elapsedNow().inWholeNanoseconds
    }

    actual fun printStdout(text: String) {
        val stream = stdout ?: return
        val bytes = text.encodeToByteArray()
        if (bytes.isNotEmpty()) {
            bytes.usePinned { pinned ->
                fwrite(pinned.addressOf(0), 1uL, bytes.size.toULong(), stream)
            }
        }
        fflush(stream)
    }

    actual fun printStderr(text: String) {
        val stream = stderr ?: return
        val bytes = text.encodeToByteArray()
        if (bytes.isNotEmpty()) {
            bytes.usePinned { pinned ->
                fwrite(pinned.addressOf(0), 1uL, bytes.size.toULong(), stream)
            }
        }
        fflush(stream)
    }

    actual fun encodePng(image: RgbaImage): ByteArray {
        return encodeRgbaToPngSkiko(image)
    }

    actual fun decodePng(bytes: ByteArray): RgbaImage {
        return decodePngToRgbaSkiko(bytes)
    }

    private fun isDirectory(path: String): Boolean = memScoped {
        val attrs = GetFileAttributesW(path.replace('/', '\\').wcstr.ptr)
        attrs != INVALID_FILE_ATTRIBUTES && (attrs and FILE_ATTRIBUTE_DIRECTORY.toUInt()) != 0u
    }

    private fun readAllFromFile(file: CPointer<FILE>): ByteArray {
        val chunks = ArrayList<ByteArray>()
        var total = 0L
        memScoped {
            val bufferSize = 16 * 1024
            val buf = allocArray<ByteVar>(bufferSize)
            while (true) {
                val readCount = fread(buf, 1uL, bufferSize.toULong(), file)
                if (readCount > 0uL) {
                    val count = readCount.toInt()
                    total += count.toLong()
                    check(total <= Int.MAX_VALUE.toLong()) {
                        "File exceeds maximum supported size (${Int.MAX_VALUE} bytes)"
                    }
                    val chunk = ByteArray(count)
                    chunk.usePinned { pinned ->
                        memcpy(pinned.addressOf(0), buf, readCount)
                    }
                    chunks.add(chunk)
                }
                if (readCount < bufferSize.toULong()) {
                    if (ferror(file) != 0) {
                        throw IllegalStateException("I/O error while reading file")
                    }
                    break
                }
            }
        }
        if (total == 0L) return ByteArray(0)
        val result = ByteArray(total.toInt())
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(result, offset)
            offset += chunk.size
        }
        return result
    }
}
