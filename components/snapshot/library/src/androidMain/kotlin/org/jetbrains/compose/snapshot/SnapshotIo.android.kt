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

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream
import kotlin.math.abs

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

    /**
     * Encodes straight (unpremultiplied) RGBA8888 pixels to a lossless canonical PNG byte array.
     *
     * Always uses the pure-Kotlin straight RGBA8888 encoder so output is byte-order-independent
     * across Windows/macOS/Linux Robolectric and physical Android devices with zero premul drift.
     */
    actual fun encodePng(image: RgbaImage): ByteArray {
        val expectedBytes = image.width.toLong() * image.height.toLong() * 4L
        require(image.width > 0 && image.height > 0) {
            "Image dimensions must be positive, got ${image.width}x${image.height}"
        }
        require(image.pixels.size.toLong() == expectedBytes) {
            "RGBA pixel buffer size mismatch: expected $expectedBytes bytes for ${image.width}x${image.height}, got ${image.pixels.size}"
        }
        return encodePurePngRgba(image)
    }

    /**
     * Decodes a PNG byte array into straight (unpremultiplied) RGBA8888 pixels.
     */
    actual fun decodePng(bytes: ByteArray): RgbaImage {
        require(bytes.isNotEmpty()) { "PNG byte array must not be empty" }
        val decoded = try {
            val options = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inPremultiplied = false
                inScaled = false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
                }
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } catch (e: RuntimeException) {
            if (e.message?.contains("not mocked") == true) {
                return decodePurePngRgba(bytes)
            }
            throw e
        } ?: throw IllegalArgumentException("Failed to decode PNG image (${bytes.size} bytes)")
        return try {
            bitmapToRgbaImage(decoded)
        } finally {
            decoded.recycle()
        }
    }
}

private const val MAX_DECODED_RGBA_BYTES: Long = 256L * 1024L * 1024L

private val PNG_SIG = byteArrayOf(
    0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
)

private val isBitmapBufferBgra: Boolean by lazy {
    val probe = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    try {
        probe.isPremultiplied = false
        probe.eraseColor(0xFFFF0000.toInt())
        val bytes = ByteArray(4)
        probe.copyPixelsToBuffer(ByteBuffer.wrap(bytes))
        (bytes[0].toInt() and 0xFF) == 0 && (bytes[2].toInt() and 0xFF) == 0xFF
    } finally {
        probe.recycle()
    }
}

private fun encodePurePngRgba(image: RgbaImage): ByteArray {
    val out = ByteArrayOutputStream(image.pixels.size / 2 + 128)
    out.write(PNG_SIG)
    val ihdr = ByteArrayOutputStream(13)
    DataOutputStream(ihdr).apply {
        writeInt(image.width)
        writeInt(image.height)
        writeByte(8) // bit depth
        writeByte(6) // color type RGBA
        writeByte(0) // compression
        writeByte(0) // filter
        writeByte(0) // interlace
    }
    writePngChunk(out, "IHDR", ihdr.toByteArray())

    val idatRaw = ByteArrayOutputStream()
    DeflaterOutputStream(idatRaw).use { def ->
        val rowBytes = image.width * 4
        for (y in 0 until image.height) {
            def.write(0) // filter type None
            def.write(image.pixels, y * rowBytes, rowBytes)
        }
    }
    writePngChunk(out, "IDAT", idatRaw.toByteArray())
    writePngChunk(out, "IEND", ByteArray(0))
    return out.toByteArray()
}

private fun writePngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
    val dos = DataOutputStream(out)
    dos.writeInt(data.size)
    val typeBytes = type.toByteArray(StandardCharsets.US_ASCII)
    out.write(typeBytes)
    out.write(data)
    val crc = CRC32()
    crc.update(typeBytes)
    crc.update(data)
    dos.writeInt(crc.value.toInt())
}

private fun decodePurePngRgba(bytes: ByteArray): RgbaImage {
    require(bytes.size >= 8 && PNG_SIG.indices.all { bytes[it] == PNG_SIG[it] }) {
        "Invalid PNG signature"
    }
    val buf = ByteBuffer.wrap(bytes)
    buf.position(8)
    var sawIhdr = false
    var sawIend = false
    var width = 0
    var height = 0
    var colorType = 0
    val idat = ByteArrayOutputStream()
    val crc = CRC32()

    while (buf.remaining() >= 12) {
        val len = buf.int
        val typeBytes = ByteArray(4)
        buf.get(typeBytes)
        require(len >= 0 && len.toLong() <= buf.remaining().toLong() - 4L) {
            "Invalid PNG chunk length $len (remaining ${buf.remaining()})"
        }
        val data = ByteArray(len)
        buf.get(data)
        val storedCrc = buf.int
        crc.reset()
        crc.update(typeBytes)
        crc.update(data)
        val computedCrc = crc.value.toInt()
        val type = String(typeBytes, StandardCharsets.US_ASCII)
        require(computedCrc == storedCrc) {
            "PNG CRC mismatch in chunk '$type': expected $storedCrc, got $computedCrc"
        }

        when (type) {
            "IHDR" -> {
                require(!sawIhdr) { "Duplicate PNG IHDR chunk" }
                require(data.size == 13) { "Invalid PNG IHDR size: ${data.size}" }
                val h = ByteBuffer.wrap(data)
                width = h.int
                height = h.int
                val bitDepth = h.get().toInt() and 0xFF
                colorType = h.get().toInt() and 0xFF
                val compression = h.get().toInt() and 0xFF
                val filter = h.get().toInt() and 0xFF
                val interlace = h.get().toInt() and 0xFF
                require(width > 0 && height > 0) { "Invalid PNG dimensions: ${width}x${height}" }
                require(bitDepth == 8) { "Unsupported PNG bit depth: $bitDepth (expected 8)" }
                require(colorType == 6 || colorType == 2) {
                    "Unsupported PNG color type: $colorType (expected 2 RGB or 6 RGBA)"
                }
                require(compression == 0) { "Unsupported PNG compression method: $compression" }
                require(filter == 0) { "Unsupported PNG filter method: $filter" }
                require(interlace == 0) { "Unsupported PNG interlace method: $interlace" }
                val rgbaBytes = width.toLong() * height.toLong() * 4L
                require(rgbaBytes <= MAX_DECODED_RGBA_BYTES) {
                    "PNG dimensions ${width}x${height} exceed maximum decoded size ($MAX_DECODED_RGBA_BYTES bytes)"
                }
                sawIhdr = true
            }
            "IDAT" -> {
                require(sawIhdr) { "PNG IDAT chunk appeared before IHDR" }
                idat.write(data)
            }
            "IEND" -> {
                sawIend = true
                break
            }
        }
    }

    require(sawIhdr && width > 0 && height > 0) { "Missing PNG IHDR dimensions" }
    require(sawIend) { "Missing PNG IEND chunk" }
    require(idat.size() > 0) { "Missing PNG IDAT data" }

    val bpp = if (colorType == 6) 4 else 3
    val srcRowBytes = width * bpp
    val expectedRawLong = height.toLong() * (srcRowBytes.toLong() + 1L)
    val raw = InflaterInputStream(idat.toByteArray().inputStream()).use { inf ->
        val baos = ByteArrayOutputStream(expectedRawLong.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        val chunk = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = inf.read(chunk)
            if (read <= 0) break
            total += read
            require(total <= expectedRawLong) {
                "Inflated PNG data exceeds expected length ($expectedRawLong bytes)"
            }
            baos.write(chunk, 0, read)
        }
        baos.toByteArray()
    }
    require(raw.size.toLong() == expectedRawLong) {
        "Inflated PNG byte length mismatch: expected $expectedRawLong, got ${raw.size}"
    }

    val dstRowBytes = width * 4
    val pixels = ByteArray(width * height * 4)
    val prevRow = ByteArray(srcRowBytes)
    val curRow = ByteArray(srcRowBytes)

    for (y in 0 until height) {
        val rowStart = y * (srcRowBytes + 1)
        val filterType = raw[rowStart].toInt() and 0xFF
        val srcOffset = rowStart + 1
        when (filterType) {
            0 -> raw.copyInto(curRow, 0, srcOffset, srcOffset + srcRowBytes)
            1 -> {
                for (x in 0 until srcRowBytes) {
                    val left = if (x >= bpp) curRow[x - bpp].toInt() and 0xFF else 0
                    curRow[x] = (((raw[srcOffset + x].toInt() and 0xFF) + left) and 0xFF).toByte()
                }
            }
            2 -> {
                for (x in 0 until srcRowBytes) {
                    val up = prevRow[x].toInt() and 0xFF
                    curRow[x] = (((raw[srcOffset + x].toInt() and 0xFF) + up) and 0xFF).toByte()
                }
            }
            3 -> {
                for (x in 0 until srcRowBytes) {
                    val left = if (x >= bpp) curRow[x - bpp].toInt() and 0xFF else 0
                    val up = prevRow[x].toInt() and 0xFF
                    curRow[x] = (((raw[srcOffset + x].toInt() and 0xFF) + ((left + up) ushr 1)) and 0xFF).toByte()
                }
            }
            4 -> {
                for (x in 0 until srcRowBytes) {
                    val left = if (x >= bpp) curRow[x - bpp].toInt() and 0xFF else 0
                    val up = prevRow[x].toInt() and 0xFF
                    val upLeft = if (x >= bpp) prevRow[x - bpp].toInt() and 0xFF else 0
                    curRow[x] = (((raw[srcOffset + x].toInt() and 0xFF) + paethPredictor(left, up, upLeft)) and 0xFF).toByte()
                }
            }
            else -> throw IllegalArgumentException("Unsupported PNG filter type: $filterType at row $y")
        }

        val dstOffset = y * dstRowBytes
        if (colorType == 6) {
            curRow.copyInto(pixels, dstOffset, 0, srcRowBytes)
        } else {
            var si = 0
            var di = dstOffset
            while (si < srcRowBytes) {
                pixels[di++] = curRow[si++]
                pixels[di++] = curRow[si++]
                pixels[di++] = curRow[si++]
                pixels[di++] = 0xFF.toByte()
            }
        }
        curRow.copyInto(prevRow, 0, 0, srcRowBytes)
    }

    return RgbaImage(width, height, pixels)
}

private fun paethPredictor(a: Int, b: Int, c: Int): Int {
    val p = a + b - c
    val pa = abs(p - a)
    val pb = abs(p - b)
    val pc = abs(p - c)
    return when {
        pa <= pb && pa <= pc -> a
        pb <= pc -> b
        else -> c
    }
}

/**
 * Converts an Android [Bitmap] into straight (unpremultiplied) RGBA8888 [RgbaImage].
 *
 * For already-unpremultiplied `ARGB_8888` bitmaps, copies bytes directly via
 * [Bitmap.copyPixelsToBuffer] to avoid quantization loss, swapping `R <-> B` when the platform
 * buffer order is BGRA (e.g., Windows Robolectric Skia `kN32`). For premultiplied bitmaps (such as
 * those rendered via [android.graphics.Canvas]), uses [Bitmap.getPixels] so Android unpremultiplies
 * color channels accurately into `0xAARRGGBB` ints.
 */
internal fun bitmapToRgbaImage(bitmap: Bitmap): RgbaImage {
    val width = bitmap.width
    val height = bitmap.height
    require(width > 0 && height > 0) {
        "Bitmap dimensions must be positive, got ${width}x${height}"
    }

    var working = bitmap
    var ownsWorking = false
    try {
        if (working.config != Bitmap.Config.ARGB_8888) {
            working = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                ?: throw IllegalStateException("Failed to convert bitmap (${bitmap.config}) to ARGB_8888")
            ownsWorking = true
        }

        val pixelCount = width * height
        val out = ByteArray(pixelCount * 4)
        if (!working.isPremultiplied) {
            val buffer = ByteBuffer.wrap(out)
            working.copyPixelsToBuffer(buffer)
            if (isBitmapBufferBgra) {
                var i = 0
                while (i < out.size) {
                    val tmp = out[i]
                    out[i] = out[i + 2]
                    out[i + 2] = tmp
                    i += 4
                }
            }
            return RgbaImage(width, height, out)
        }

        val argb = IntArray(pixelCount)
        working.getPixels(argb, 0, width, 0, 0, width, height)
        var di = 0
        for (i in 0 until pixelCount) {
            val px = argb[i]
            out[di++] = ((px ushr 16) and 0xFF).toByte()
            out[di++] = ((px ushr 8) and 0xFF).toByte()
            out[di++] = (px and 0xFF).toByte()
            out[di++] = ((px ushr 24) and 0xFF).toByte()
        }
        return RgbaImage(width, height, out)
    } finally {
        if (ownsWorking) {
            working.recycle()
        }
    }
}

actual fun createDefaultSnapshotEngine(): SnapshotEngine = AndroidSnapshotEngine()
