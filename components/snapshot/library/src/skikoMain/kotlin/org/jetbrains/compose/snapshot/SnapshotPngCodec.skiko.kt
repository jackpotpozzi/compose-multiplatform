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

import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Surface

private const val MAX_RASTER_BYTES: Long = 256L * 1024L * 1024L

private fun validateRgbaRowBytes(width: Int, height: Int, label: String): Int {
    require(width > 0 && height > 0) {
        "$label dimensions must be positive, got ${width}x${height}"
    }
    val rowBytes = width.toLong() * 4L
    val totalBytes = rowBytes * height.toLong()
    require(rowBytes <= Int.MAX_VALUE && totalBytes <= MAX_RASTER_BYTES) {
        "$label ${width}x${height} ($totalBytes bytes) exceeds maximum allowed buffer size ($MAX_RASTER_BYTES bytes)"
    }
    return rowBytes.toInt()
}

/**
 * Encodes straight (unpremultiplied) RGBA8888 pixel data into PNG bytes using Skia.
 */
internal fun encodeRgbaToPngSkiko(image: RgbaImage): ByteArray {
    require(image.width > 0 && image.height > 0) {
        "Image dimensions must be positive, got ${image.width}x${image.height}"
    }
    val rowBytes = image.width.toLong() * 4L
    val expectedSize = rowBytes * image.height.toLong()
    require(rowBytes <= Int.MAX_VALUE && image.pixels.size.toLong() == expectedSize) {
        "RGBA pixel buffer size mismatch: expected $expectedSize bytes for ${image.width}x${image.height}, got ${image.pixels.size}"
    }

    val info = ImageInfo(
        width = image.width,
        height = image.height,
        colorType = ColorType.RGBA_8888,
        alphaType = ColorAlphaType.UNPREMUL,
        colorSpace = ColorSpace.sRGB,
    )

    var bitmap: Bitmap? = null
    var skImage: Image? = null
    var data: org.jetbrains.skia.Data? = null
    try {
        bitmap = Bitmap()
        check(bitmap.installPixels(info, image.pixels, rowBytes.toInt())) {
            "Failed to install RGBA pixels into Skia Bitmap (${image.width}x${image.height})"
        }
        skImage = Image.makeFromBitmap(bitmap)
        data = skImage.encodeToData(EncodedImageFormat.PNG)
            ?: error("Skia Image.encodeToData(PNG) returned null for ${image.width}x${image.height}")
        return data.bytes
    } finally {
        data?.close()
        skImage?.close()
        bitmap?.close()
    }
}

/**
 * Decodes PNG bytes into canonical straight (unpremultiplied) RGBA8888 sRGB pixels using Skia.
 */
internal fun decodePngToRgbaSkiko(bytes: ByteArray): RgbaImage {
    require(bytes.isNotEmpty()) { "PNG byte array must not be empty" }

    var skImage: Image? = null
    var bitmap: Bitmap? = null
    try {
        skImage = Image.makeFromEncoded(bytes)
        val width = skImage.width
        val height = skImage.height
        val rowBytes = validateRgbaRowBytes(width, height, "Decoded PNG")
        val info = ImageInfo(
            width = width,
            height = height,
            colorType = ColorType.RGBA_8888,
            alphaType = ColorAlphaType.UNPREMUL,
            colorSpace = ColorSpace.sRGB,
        )
        bitmap = Bitmap()
        check(bitmap.allocPixels(info)) {
            "Failed to allocate Skia Bitmap for decoded PNG (${width}x${height})"
        }
        check(skImage.readPixels(bitmap, 0, 0)) {
            "Skia Image.readPixels failed for decoded PNG (${width}x${height})"
        }
        val pixels = bitmap.readPixels(info, rowBytes, 0, 0)
            ?: error("Skia Bitmap.readPixels returned null for decoded PNG (${width}x${height})")
        return RgbaImage(width, height, pixels)
    } finally {
        bitmap?.close()
        skImage?.close()
    }
}

/**
 * Reads pixels from a Skia [Surface] into canonical straight (unpremultiplied) RGBA8888 sRGB order,
 * avoiding BGRA vs RGBA channel swap issues across Windows, Linux, and macOS.
 */
internal fun readSurfaceRgbaSkiko(surface: Surface): RgbaImage {
    val width = surface.width
    val height = surface.height
    val rowBytes = validateRgbaRowBytes(width, height, "Surface")
    surface.flushAndSubmit(syncCpu = true)
    val info = ImageInfo(
        width = width,
        height = height,
        colorType = ColorType.RGBA_8888,
        alphaType = ColorAlphaType.UNPREMUL,
        colorSpace = ColorSpace.sRGB,
    )
    var bitmap: Bitmap? = null
    try {
        bitmap = Bitmap()
        check(bitmap.allocPixels(info)) {
            "Failed to allocate Skia Bitmap for Surface readback (${width}x${height})"
        }
        check(surface.readPixels(bitmap, 0, 0)) {
            "Skia Surface.readPixels failed for ${width}x${height} surface"
        }
        val pixels = bitmap.readPixels(info, rowBytes, 0, 0)
            ?: error("Skia Bitmap.readPixels returned null for Surface (${width}x${height})")
        return RgbaImage(width, height, pixels)
    } finally {
        bitmap?.close()
    }
}
