package org.jetbrains.compose.snapshot

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Axis-aligned pixel rectangle `[x, y, width, height]` in image pixel coordinates. */
data class PixelRect(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
) {
    /**
     * Clamps this rectangle to `[0, maxW) x [0, maxH)` using overflow-safe arithmetic.
     * Returns `null` if the clamped rectangle is empty or bounds are non-positive.
     */
    fun clampedTo(maxW: Int, maxH: Int): PixelRect? {
        if (maxW <= 0 || maxH <= 0 || width <= 0 || height <= 0) return null
        val x0 = x.toLong().coerceIn(0L, maxW.toLong())
        val y0 = y.toLong().coerceIn(0L, maxH.toLong())
        val x1 = (x.toLong() + width.toLong()).coerceIn(0L, maxW.toLong())
        val y1 = (y.toLong() + height.toLong()).coerceIn(0L, maxH.toLong())
        if (x1 <= x0 || y1 <= y0) return null
        return PixelRect(
            x = x0.toInt(),
            y = y0.toInt(),
            width = (x1 - x0).toInt(),
            height = (y1 - y0).toInt(),
        )
    }

    companion object {
        /** Converts a logical dp rectangle into a whole-pixel rect rounded outward and clamped. */
        fun fromDpRoundedOut(
            xDp: Float,
            yDp: Float,
            widthDp: Float,
            heightDp: Float,
            scale: Float,
            maxW: Int,
            maxH: Int,
        ): PixelRect? {
            if (!xDp.isFinite() || !yDp.isFinite() || !widthDp.isFinite() || !heightDp.isFinite() || !scale.isFinite()) {
                return null
            }
            if (widthDp <= 0f || heightDp <= 0f || scale <= 0f || maxW <= 0 || maxH <= 0) return null
            val s = scale.toDouble()
            val eps = 1e-6
            val x0 = floor(xDp.toDouble() * s + eps).coerceIn(0.0, maxW.toDouble()).toInt()
            val y0 = floor(yDp.toDouble() * s + eps).coerceIn(0.0, maxH.toDouble()).toInt()
            val x1 = ceil((xDp.toDouble() + widthDp.toDouble()) * s - eps).coerceIn(0.0, maxW.toDouble()).toInt()
            val y1 = ceil((yDp.toDouble() + heightDp.toDouble()) * s - eps).coerceIn(0.0, maxH.toDouble()).toInt()
            if (x1 <= x0 || y1 <= y0) return null
            return PixelRect(x0, y0, x1 - x0, y1 - y0)
        }
    }
}

/** Tightly packed RGBA8888 image buffer (`pixels.size == width * height * 4`). */
data class RgbaImage(
    val width: Int,
    val height: Int,
    val pixels: ByteArray,
) {
    init {
        require(width > 0 && height > 0) { "RgbaImage dimensions must be > 0, got ${width}x${height}" }
        val expected = width.toLong() * height.toLong() * 4L
        require(expected == pixels.size.toLong()) {
            "RgbaImage pixel buffer size (${pixels.size}) does not match ${width}x${height}x4 ($expected)"
        }
    }

    /** Returns a deep copy of this image. */
    fun copyOf(): RgbaImage = RgbaImage(width, height, pixels.copyOf())

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RgbaImage) return false
        return width == other.width && height == other.height && pixels.contentEquals(other.pixels)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + pixels.contentHashCode()
        return result
    }
}

/** Result of comparing a baseline [RgbaImage] against an actual rendered [RgbaImage]. */
data class DiffResult(
    val width: Int,
    val height: Int,
    val baselineWidth: Int,
    val baselineHeight: Int,
    val totalPixels: Int,
    val diffPixels: Int,
    val diffPercent: Double,
    val maxChannelDelta: Int,
    val passed: Boolean,
    val diffImage: RgbaImage?,
) {
    fun toJson(): JsonValue = jsonObject {
        put("width", width)
        put("height", height)
        put("baselineWidth", baselineWidth)
        put("baselineHeight", baselineHeight)
        put("totalPixels", totalPixels)
        put("diffPixels", diffPixels)
        put("diffPercent", round3(diffPercent))
        put("maxChannelDelta", maxChannelDelta)
        put("passed", passed)
    }
}

private const val MAX_BUFFER_BYTES: Long = 256L * 1024L * 1024L // 256 MiB safety cap matching Rune spirit.
private const val GAP_GRAY: Byte = 128.toByte()
private const val OPAQUE_ALPHA: Byte = 255.toByte()

/** Crops [rect] out of [image], throwing [IllegalArgumentException] if [rect] does not fit. */
fun cropRgba(image: RgbaImage, rect: PixelRect): RgbaImage {
    require(rect.width > 0 && rect.height > 0) {
        "Crop dimensions must be > 0, got ${rect.width}x${rect.height}"
    }
    val x0 = rect.x.toLong()
    val y0 = rect.y.toLong()
    val x1 = x0 + rect.width.toLong()
    val y1 = y0 + rect.height.toLong()
    require(x0 >= 0L && y0 >= 0L && x1 <= image.width.toLong() && y1 <= image.height.toLong()) {
        "Crop rect (${rect.x},${rect.y},${rect.width},${rect.height}) is outside ${image.width}x${image.height}"
    }
    require(rect.width.toLong() <= (MAX_BUFFER_BYTES / 4L) / rect.height.toLong()) {
        "Crop buffer too large: ${rect.width}x${rect.height}"
    }
    val outBytes = rect.width.toLong() * rect.height.toLong() * 4L
    val out = ByteArray(outBytes.toInt())
    val rowBytes = rect.width * 4
    val srcStride = image.width * 4
    for (r in 0 until rect.height) {
        val srcOff = (rect.y + r) * srcStride + rect.x * 4
        val dstOff = r * rowBytes
        image.pixels.copyInto(out, dstOff, srcOff, srcOff + rowBytes)
    }
    return RgbaImage(rect.width, rect.height, out)
}

/**
 * Extracts [rect] from [image], zero-padding (transparent black) any pixels that lie outside
 * the source image bounds (useful for locked video/clip rectangles across resizes).
 */
fun padRgba(image: RgbaImage, rect: PixelRect): RgbaImage {
    require(rect.width > 0 && rect.height > 0) {
        "Pad rect dimensions must be > 0, got ${rect.width}x${rect.height}"
    }
    require(rect.width.toLong() <= (MAX_BUFFER_BYTES / 4L) / rect.height.toLong()) {
        "Pad buffer too large: ${rect.width}x${rect.height}"
    }
    val outBytes = rect.width.toLong() * rect.height.toLong() * 4L
    val out = ByteArray(outBytes.toInt())
    val clamped = rect.clampedTo(image.width, image.height) ?: return RgbaImage(rect.width, rect.height, out)
    val copyBytes = clamped.width * 4
    val srcStride = image.width * 4
    val dstStride = rect.width * 4
    val dstXOff = (clamped.x - rect.x) * 4
    val dstYOff = clamped.y - rect.y
    for (r in 0 until clamped.height) {
        val srcOff = (clamped.y + r) * srcStride + clamped.x * 4
        val dstOff = (dstYOff + r) * dstStride + dstXOff
        image.pixels.copyInto(out, dstOff, srcOff, srcOff + copyBytes)
    }
    return RgbaImage(rect.width, rect.height, out)
}

/**
 * Stacks [cropsPx] vertically into a single tile image separated by [gapPx] neutral-gray pixels.
 * When [cropsPx] is empty, returns a copy of the whole [image].
 */
fun composeFrameTile(
    image: RgbaImage,
    cropsPx: List<PixelRect>,
    gapPx: Int = 4,
): RgbaImage {
    require(gapPx >= 0) { "gapPx must be >= 0, got $gapPx" }
    if (cropsPx.isEmpty()) return image.copyOf()

    var maxW = 0L
    var totalH = 0L
    for ((idx, rect) in cropsPx.withIndex()) {
        require(rect.width > 0 && rect.height > 0) {
            "Crop #$idx dimensions must be > 0, got ${rect.width}x${rect.height}"
        }
        val right = rect.x.toLong() + rect.width.toLong()
        val bottom = rect.y.toLong() + rect.height.toLong()
        require(rect.x >= 0 && rect.y >= 0 && right <= image.width.toLong() && bottom <= image.height.toLong()) {
            "Crop #$idx (${rect.x},${rect.y},${rect.width},${rect.height}) is outside ${image.width}x${image.height}"
        }
        if (rect.width.toLong() > maxW) maxW = rect.width.toLong()
        if (idx > 0) {
            require(gapPx.toLong() <= Int.MAX_VALUE.toLong() - totalH) { "Frame tile height overflow" }
            totalH += gapPx.toLong()
        }
        require(rect.height.toLong() <= Int.MAX_VALUE.toLong() - totalH) { "Frame tile height overflow" }
        totalH += rect.height.toLong()
    }
    require(maxW > 0L && totalH > 0L && maxW <= (MAX_BUFFER_BYTES / 4L) / totalH) {
        "Frame tile buffer too large: ${maxW}x${totalH}"
    }
    val tw = maxW.toInt()
    val th = totalH.toInt()
    val out = fillGrayOpaque(tw, th)
    val srcStride = image.width * 4
    val dstStride = tw * 4
    var oy = 0
    for (rect in cropsPx) {
        val rowBytes = rect.width * 4
        for (r in 0 until rect.height) {
            val srcOff = (rect.y + r) * srcStride + rect.x * 4
            val dstOff = (oy + r) * dstStride
            image.pixels.copyInto(out, dstOff, srcOff, srcOff + rowBytes)
        }
        oy += rect.height + gapPx
    }
    return RgbaImage(tw, th, out)
}

/**
 * Tiles [tiles] into a contact-sheet filmstrip grid with up to [cols] columns and [gapPx] gray
 * gutters. All tiles are expected to share the same cell dimensions (if mixed, cells size to max).
 */
fun composeStrip(
    tiles: List<RgbaImage>,
    cols: Int = 6,
    gapPx: Int = 4,
): RgbaImage {
    require(tiles.isNotEmpty()) { "Cannot compose an empty strip" }
    require(cols >= 1) { "cols must be >= 1, got $cols" }
    require(gapPx >= 0) { "gapPx must be >= 0, got $gapPx" }

    val cellW = tiles.maxOf { it.width }.toLong()
    val cellH = tiles.maxOf { it.height }.toLong()
    val actualCols = min(tiles.size, cols).toLong()
    val rows = ((tiles.size.toLong() + actualCols - 1L) / actualCols)
    val gap = gapPx.toLong()
    val maxDim = Int.MAX_VALUE.toLong()
    require(cellW > 0L && actualCols <= maxDim / cellW) {
        "Strip width overflow: ${actualCols}x${cellW}"
    }
    val colWidthSum = actualCols * cellW
    val colGapSum = if (actualCols > 1L) {
        require(gap <= (maxDim - colWidthSum) / (actualCols - 1L)) {
            "Strip width overflow with gap"
        }
        (actualCols - 1L) * gap
    } else {
        0L
    }
    val totalW = colWidthSum + colGapSum

    require(cellH > 0L && rows <= maxDim / cellH) {
        "Strip height overflow: ${rows}x${cellH}"
    }
    val rowHeightSum = rows * cellH
    val rowGapSum = if (rows > 1L) {
        require(gap <= (maxDim - rowHeightSum) / (rows - 1L)) {
            "Strip height overflow with gap"
        }
        (rows - 1L) * gap
    } else {
        0L
    }
    val totalH = rowHeightSum + rowGapSum

    require(totalW >= 1L && totalH >= 1L && totalW <= (MAX_BUFFER_BYTES / 4L) / totalH) {
        "Strip image too large to allocate: ${totalW}x${totalH}"
    }
    val sw = totalW.toInt()
    val sh = totalH.toInt()
    val out = fillGrayOpaque(sw, sh)
    val dstStride = sw * 4
    val colsInt = actualCols.toInt()
    val stepX = if (colsInt > 1) (cellW + gap).toInt() else 0
    val stepY = if (rows > 1L) (cellH + gap).toInt() else 0
    for (i in tiles.indices) {
        val tile = tiles[i]
        val cx = (i % colsInt) * stepX
        val cy = (i / colsInt) * stepY
        val rowBytes = tile.width * 4
        val srcStride = tile.width * 4
        for (r in 0 until tile.height) {
            val srcOff = r * srcStride
            val dstOff = (cy + r) * dstStride + cx * 4
            tile.pixels.copyInto(out, dstOff, srcOff, srcOff + rowBytes)
        }
    }
    return RgbaImage(sw, sh, out)
}

/**
 * Compares [baseline] and [actual] pixel by pixel with per-channel tolerance [channelTolerance].
 * Differing pixels are highlighted in vivid magenta over dimmed grayscale actual pixels.
 */
fun diffImages(
    baseline: RgbaImage,
    actual: RgbaImage,
    thresholdPercent: Double = 0.0,
    channelTolerance: Int = 2,
    generateDiffImage: Boolean = true,
): DiffResult {
    require(thresholdPercent.isFinite() && thresholdPercent >= 0.0 && thresholdPercent <= 100.0) {
        "thresholdPercent must be in [0, 100], got $thresholdPercent"
    }
    require(channelTolerance in 0..255) {
        "channelTolerance must be in [0, 255], got $channelTolerance"
    }

    val outW = max(baseline.width, actual.width)
    val outH = max(baseline.height, actual.height)
    val totalPixelsLong = outW.toLong() * outH.toLong()
    val diffPixelsBuf = if (generateDiffImage) {
        require(totalPixelsLong in 1L..Int.MAX_VALUE.toLong() && outW.toLong() <= (MAX_BUFFER_BYTES / 4L) / outH.toLong()) {
            "Diff image buffer too large: ${outW}x${outH}"
        }
        ByteArray((totalPixelsLong * 4L).toInt())
    } else {
        null
    }

    var diffPixelsLong = 0L
    var maxDelta = 0
    val basePx = baseline.pixels
    val actPx = actual.pixels
    val baseW = baseline.width
    val baseH = baseline.height
    val actW = actual.width
    val actH = actual.height

    for (y in 0 until outH) {
        val inBaseY = y < baseH
        val inActY = y < actH
        for (x in 0 until outW) {
            val inBase = inBaseY && x < baseW
            val inAct = inActY && x < actW

            if (inBase && inAct) {
                val bOff = (y * baseW + x) * 4
                val aOff = (y * actW + x) * 4
                val br = basePx[bOff].toInt() and 0xFF
                val bg = basePx[bOff + 1].toInt() and 0xFF
                val bb = basePx[bOff + 2].toInt() and 0xFF
                val ba = basePx[bOff + 3].toInt() and 0xFF

                val ar = actPx[aOff].toInt() and 0xFF
                val ag = actPx[aOff + 1].toInt() and 0xFF
                val ab = actPx[aOff + 2].toInt() and 0xFF
                val aa = actPx[aOff + 3].toInt() and 0xFF

                // Two fully transparent pixels are visually identical regardless of RGB noise.
                val delta = if (ba == 0 && aa == 0) {
                    0
                } else {
                    maxOf(abs(br - ar), abs(bg - ag), abs(bb - ab), abs(ba - aa))
                }
                if (delta > maxDelta) maxDelta = delta

                if (delta > channelTolerance) {
                    diffPixelsLong++
                    if (diffPixelsBuf != null) {
                        val dstOff = (y * outW + x) * 4
                        val luma = ((ar * 77 + ag * 150 + ab * 29) shr 8) / 3
                        diffPixelsBuf[dstOff] = min(255, luma + 220).toByte()
                        diffPixelsBuf[dstOff + 1] = (luma / 4).toByte()
                        diffPixelsBuf[dstOff + 2] = min(255, luma + 160).toByte()
                        diffPixelsBuf[dstOff + 3] = OPAQUE_ALPHA
                    }
                } else if (diffPixelsBuf != null) {
                    val dstOff = (y * outW + x) * 4
                    val luma = (((ar * 77 + ag * 150 + ab * 29) shr 8) / 3 + 24).coerceIn(0, 255).toByte()
                    diffPixelsBuf[dstOff] = luma
                    diffPixelsBuf[dstOff + 1] = luma
                    diffPixelsBuf[dstOff + 2] = luma
                    diffPixelsBuf[dstOff + 3] = OPAQUE_ALPHA
                }
            } else {
                // Out-of-overlap region due to size mismatch always counts as differing.
                diffPixelsLong++
                if (maxDelta < 255) maxDelta = 255
                if (diffPixelsBuf != null) {
                    val dstOff = (y * outW + x) * 4
                    diffPixelsBuf[dstOff] = 255.toByte()
                    diffPixelsBuf[dstOff + 1] = 24.toByte()
                    diffPixelsBuf[dstOff + 2] = 112.toByte()
                    diffPixelsBuf[dstOff + 3] = OPAQUE_ALPHA
                }
            }
        }
    }

    val diffPercent = (diffPixelsLong.toDouble() / totalPixelsLong.toDouble()) * 100.0
    val sameSize = baseW == actW && baseH == actH
    val passed = sameSize && diffPercent <= thresholdPercent
    return DiffResult(
        width = outW,
        height = outH,
        baselineWidth = baseW,
        baselineHeight = baseH,
        totalPixels = totalPixelsLong.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        diffPixels = diffPixelsLong.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        diffPercent = diffPercent,
        maxChannelDelta = maxDelta,
        passed = passed,
        diffImage = diffPixelsBuf?.let { RgbaImage(outW, outH, it) },
    )
}

/**
 * Pure-Kotlin anti-aliased system chrome overlay painter for simulated mobile and desktop frames.
 */
object SystemChromePainter {
    /**
     * Paints system chrome onto a copy of [image], returning both the new image and any warnings.
     */
    fun withChrome(
        image: RgbaImage,
        device: DeviceProfile,
        isDark: Boolean,
    ): Pair<RgbaImage, List<String>> {
        val copy = image.copyOf()
        val warnings = paintChrome(copy, device, isDark)
        return copy to warnings
    }

    /**
     * Paints simulated system chrome directly onto [image] in place and returns any warnings
     * (for example if the image is too small for the target chrome overlay).
     */
    fun paintChrome(
        image: RgbaImage,
        device: DeviceProfile,
        isDark: Boolean,
    ): List<String> {
        val warnings = ArrayList<String>()
        val scale = device.scale.takeIf { it.isFinite() && it > 0f } ?: 1f
        when (device.chromeStyle) {
            ChromeStyle.None -> Unit
            ChromeStyle.Android -> paintAndroidChrome(image, device, scale, isDark, warnings)
            ChromeStyle.Ios -> paintIosChrome(image, device, scale, isDark, warnings)
            ChromeStyle.MacOs -> paintMacOsChrome(image, scale, isDark, warnings)
            ChromeStyle.Windows -> paintWindowsChrome(image, scale, isDark, warnings)
        }
        return warnings
    }

    private fun paintAndroidChrome(
        image: RgbaImage,
        device: DeviceProfile,
        scale: Float,
        isDark: Boolean,
        warnings: MutableList<String>,
    ) {
        val fgR = if (isDark) 245f else 28f
        val fgG = if (isDark) 247f else 30f
        val fgB = if (isDark) 250f else 34f
        val barAlpha = if (isDark) 0.28f else 0.16f
        val barR = if (isDark) 0f else 255f
        val barG = if (isDark) 0f else 255f
        val barB = if (isDark) 0f else 255f

        val topDp = device.safeArea.top
        if (topDp > 0f) {
            val topPx = (topDp * scale).roundToInt().coerceAtMost(image.height)
            fillRectBlend(image, 0, 0, image.width, topPx, barR, barG, barB, barAlpha)

            // Centered punch-hole camera cutout.
            val holeR = 6.5f * scale
            val cx = image.width / 2f
            val cy = min(topPx / 2f, 18f * scale)
            if (cy - holeR >= 0f && cy + holeR < image.height) {
                fillDiscAA(image, cx, cy, holeR, 10f, 10f, 12f, 1f)
                fillDiscAA(image, cx, cy, holeR * 0.42f, 28f, 34f, 48f, 1f)
            }

            // Left "9:41" bitmap clock and right signal/Wi-Fi/battery indicators.
            val pixelScale = max(1, (scale * 0.72f).roundToInt())
            val glyphH = 7 * pixelScale
            val clockW = TIME_941_WIDTH_UNITS * pixelScale
            val textY = max(2, ((topPx - glyphH) / 2f).roundToInt())
            val leftX = max(8, (20f * scale).roundToInt())
            val minStatusX = if (leftX + clockW < image.width && textY + glyphH <= image.height) {
                drawTime941(image, leftX, textY, pixelScale, fgR, fgG, fgB, 0.94f)
                leftX + clockW + max(6, (8f * scale).roundToInt())
            } else {
                warnings.add("chrome: image too narrow for Android status bar clock")
                0
            }
            drawStatusIcons(
                image = image,
                rightEdgeX = image.width - max(8, (20f * scale).roundToInt()),
                topY = textY,
                iconH = glyphH,
                scale = scale,
                r = fgR,
                g = fgG,
                b = fgB,
                minLeftX = minStatusX,
                warnings = warnings,
            )
        }

        // Bottom gesture navigation pill (108dp x 4dp, rounded ends).
        val pillW = 108f * scale
        val pillH = max(2f, 4f * scale)
        val pillBottomMargin = max(4f * scale, min(device.safeArea.bottom * scale * 0.35f, 10f * scale))
        val pillY = image.height - pillBottomMargin - pillH
        val pillX = (image.width - pillW) / 2f
        if (pillX >= 0f && pillY >= 0f && pillW < image.width) {
            fillRoundedRectAA(image, pillX, pillY, pillW, pillH, pillH / 2f, fgR, fgG, fgB, 0.72f)
        } else {
            warnings.add("chrome: image too small for Android gesture pill")
        }
    }

    private fun paintIosChrome(
        image: RgbaImage,
        device: DeviceProfile,
        scale: Float,
        isDark: Boolean,
        warnings: MutableList<String>,
    ) {
        val fgR = if (isDark) 248f else 20f
        val fgG = if (isDark) 248f else 20f
        val fgB = if (isDark) 250f else 24f

        val topDp = device.safeArea.top
        if (topDp > 0f) {
            val topPx = (topDp * scale).roundToInt().coerceAtMost(image.height)
            // Dynamic Island pill for phone-sized iOS profiles.
            val isPhone = device.isMobile
            var islandCenterY: Float? = null
            if (isPhone) {
                val islandW = min(126f * scale, image.width * 0.38f)
                val islandH = min(37f * scale, topPx * 0.68f).coerceAtLeast(1f)
                val islandY = min(11f * scale, max(0f, (topPx - islandH) / 2f))
                val islandX = (image.width - islandW) / 2f
                if (topPx >= 6 && islandY + islandH <= topPx && islandY + islandH < image.height) {
                    fillRoundedRectAA(image, islandX, islandY, islandW, islandH, islandH / 2f, 8f, 8f, 10f, 1f)
                    // Subtle camera lens dot inside Dynamic Island.
                    fillDiscAA(image, islandX + islandW - islandH * 0.55f, islandY + islandH / 2f, islandH * 0.16f, 28f, 36f, 54f, 1f)
                    islandCenterY = islandY + islandH / 2f
                }
            }

            val pixelScale = max(1, (scale * 0.78f).roundToInt())
            val glyphH = 7 * pixelScale
            val clockW = TIME_941_WIDTH_UNITS * pixelScale
            val centerY = islandCenterY ?: (topPx / 2f)
            val textY = max(2, (centerY - glyphH / 2f).roundToInt())
            val leftX = max(8, (28f * scale).roundToInt())
            val minStatusX = if (leftX + clockW < image.width && textY + glyphH <= image.height) {
                drawTime941(image, leftX, textY, pixelScale, fgR, fgG, fgB, 0.96f)
                leftX + clockW + max(6, (8f * scale).roundToInt())
            } else {
                warnings.add("chrome: image too narrow for iOS status bar clock")
                0
            }
            drawStatusIcons(
                image = image,
                rightEdgeX = image.width - max(8, (26f * scale).roundToInt()),
                topY = textY,
                iconH = glyphH,
                scale = scale,
                r = fgR,
                g = fgG,
                b = fgB,
                minLeftX = minStatusX,
                warnings = warnings,
            )
        }

        // Bottom home indicator pill (134dp x 5dp).
        val pillW = min(134f * scale, image.width * 0.45f)
        val pillH = max(2f, 5f * scale)
        val pillY = image.height - 8f * scale - pillH
        val pillX = (image.width - pillW) / 2f
        if (pillX >= 0f && pillY >= 0f) {
            fillRoundedRectAA(image, pillX, pillY, pillW, pillH, pillH / 2f, fgR, fgG, fgB, 0.78f)
        } else {
            warnings.add("chrome: image too small for iOS home indicator")
        }
    }

    private fun paintMacOsChrome(
        image: RgbaImage,
        scale: Float,
        isDark: Boolean,
        warnings: MutableList<String>,
    ) {
        val radius = 6f * scale
        val cy = 14f * scale
        val xs = floatArrayOf(18f * scale, 38f * scale, 58f * scale)
        val colors = arrayOf(
            floatArrayOf(255f, 95f, 86f),   // #FF5F56 Close
            floatArrayOf(255f, 189f, 46f),  // #FFBD2E Minimize
            floatArrayOf(39f, 201f, 63f),   // #27C93F Zoom
        )
        if (xs.last() + radius > image.width || cy + radius > image.height) {
            warnings.add("chrome: image too small for macOS traffic lights")
            return
        }
        // Subtle top window highlight hairline matching macOS window chrome.
        val hairline = if (isDark) 255f else 0f
        val hAlpha = if (isDark) 0.14f else 0.08f
        fillRectBlend(image, 0, 0, image.width, max(1, scale.roundToInt()), hairline, hairline, hairline, hAlpha)

        for (i in 0 until 3) {
            val c = colors[i]
            fillDiscAA(image, xs[i], cy, radius, c[0], c[1], c[2], 1f)
            strokeDiscRingAA(image, xs[i], cy, radius, max(0.75f, 0.5f * scale), 0f, 0f, 0f, 0.16f)
        }
    }

    private fun paintWindowsChrome(
        image: RgbaImage,
        scale: Float,
        isDark: Boolean,
        warnings: MutableList<String>,
    ) {
        if (image.height < 2) {
            warnings.add("chrome: image too short for Windows top accent hairline")
            return
        }
        val thickness = max(1, scale.roundToInt()).coerceAtMost(image.height)
        val r = if (isDark) 96f else 0f
        val g = if (isDark) 165f else 103f
        val b = if (isDark) 250f else 192f
        val alpha = if (isDark) 0.65f else 0.55f
        fillRectBlend(image, 0, 0, image.width, thickness, r, g, b, alpha)
    }

    // 5x7 crisp bitmap font for "9", ":", "4", "1"
    private val GLYPH_9 = arrayOf("01110", "10001", "10001", "01111", "00001", "00010", "01100")
    private val GLYPH_COLON = arrayOf("0", "0", "1", "0", "1", "0", "0")
    private val GLYPH_4 = arrayOf("00010", "00110", "01010", "10010", "11111", "00010", "00010")
    private val GLYPH_1 = arrayOf("00100", "01100", "00100", "00100", "00100", "00100", "01110")
    private const val TIME_941_WIDTH_UNITS = 19 // (5 + 1) + (1 + 1) + (5 + 1) + 5

    private fun drawTime941(
        image: RgbaImage,
        startX: Int,
        startY: Int,
        pixelScale: Int,
        r: Float,
        g: Float,
        b: Float,
        alpha: Float,
    ) {
        val glyphs = arrayOf(GLYPH_9, GLYPH_COLON, GLYPH_4, GLYPH_1)
        var x = startX
        for (glyph in glyphs) {
            val cols = glyph[0].length
            for (row in glyph.indices) {
                val line = glyph[row]
                for (col in 0 until cols) {
                    if (line[col] == '1') {
                        fillRectBlend(
                            image,
                            x + col * pixelScale,
                            startY + row * pixelScale,
                            pixelScale,
                            pixelScale,
                            r, g, b, alpha,
                        )
                    }
                }
            }
            x += (cols + 1) * pixelScale
        }
    }

    private fun drawStatusIcons(
        image: RgbaImage,
        rightEdgeX: Int,
        topY: Int,
        iconH: Int,
        scale: Float,
        r: Float,
        g: Float,
        b: Float,
        minLeftX: Int,
        warnings: MutableList<String>,
    ) {
        // Battery outline + fill on far right.
        val batW = max(10, (22f * scale).roundToInt())
        val batH = max(6, (11f * scale).roundToInt())
        val batX = rightEdgeX - batW
        val batY = (topY + (iconH - batH) / 2).coerceAtLeast(0)
        val capW = max(1, (1.8f * scale).roundToInt())
        val capH = max(2, batH / 2)
        if (batX < minLeftX || batY + batH > image.height) {
            warnings.add("chrome: image too small for status bar battery icon")
            return
        }

        val stroke = max(1, (1f * scale).roundToInt())
        val sideH = (batH - stroke * 2).coerceAtLeast(0)
        // Outer border (shorten vertical sides so corners are not double-blended).
        fillRectBlend(image, batX, batY, batW, stroke, r, g, b, 0.85f)
        fillRectBlend(image, batX, batY + batH - stroke, batW, stroke, r, g, b, 0.85f)
        if (sideH > 0) {
            fillRectBlend(image, batX, batY + stroke, stroke, sideH, r, g, b, 0.85f)
            fillRectBlend(image, batX + batW - stroke, batY + stroke, stroke, sideH, r, g, b, 0.85f)
        }
        // Terminal cap
        fillRectBlend(image, batX + batW + 1, batY + (batH - capH) / 2, capW, capH, r, g, b, 0.85f)
        // Inner charge (~80%)
        val pad = stroke + max(1, (0.8f * scale).roundToInt())
        val innerW = max(1, ((batW - pad * 2) * 0.8f).roundToInt())
        val innerH = max(1, batH - pad * 2)
        fillRectBlend(image, batX + pad, batY + pad, innerW, innerH, r, g, b, 0.92f)

        // Wi-Fi arc bars (simplified concentric top-arc dots).
        val wifiGap = max(4, (7f * scale).roundToInt())
        val wifiCx = (batX - wifiGap - 6f * scale)
        val wifiCy = (batY + batH - max(1f, 1.2f * scale))
        if (wifiCx - 6.4f * scale - 1f >= minLeftX) {
            fillDiscAA(image, wifiCx, wifiCy, max(1f, 1.3f * scale), r, g, b, 0.92f)
            drawWifiArc(image, wifiCx, wifiCy, 3.8f * scale, max(1f, 1.2f * scale), r, g, b, 0.9f)
            drawWifiArc(image, wifiCx, wifiCy, 6.4f * scale, max(1f, 1.2f * scale), r, g, b, 0.9f)
        } else {
            warnings.add("chrome: image too narrow for status bar Wi-Fi icon")
            return
        }

        // Cellular signal bars (4 ascending vertical bars).
        val sigGap = max(4, (7f * scale).roundToInt())
        val barW = max(1, (2.2f * scale).roundToInt())
        val barStep = barW + max(1, (1.4f * scale).roundToInt())
        val sigStartX = (wifiCx - 8f * scale - sigGap - barStep * 4).roundToInt()
        if (sigStartX >= minLeftX) {
            for (i in 0 until 4) {
                val h = max(2, ((batH * (i + 1)) / 4.0).roundToInt())
                fillRectBlend(
                    image,
                    sigStartX + i * barStep,
                    batY + batH - h,
                    barW,
                    h,
                    r, g, b, 0.92f,
                )
            }
        } else {
            warnings.add("chrome: image too narrow for status bar signal icon")
        }
    }

    private fun drawWifiArc(
        image: RgbaImage,
        cx: Float,
        cy: Float,
        radius: Float,
        thickness: Float,
        r: Float,
        g: Float,
        b: Float,
        alpha: Float,
    ) {
        val minX = floor(cx - radius - thickness).toInt().coerceAtLeast(0)
        val maxX = ceil(cx + radius + thickness).toInt().coerceAtMost(image.width - 1)
        val minY = floor(cy - radius - thickness).toInt().coerceAtLeast(0)
        val maxY = floor(cy - 1f).toInt().coerceAtMost(image.height - 1)
        val halfT = thickness / 2f
        for (y in minY..maxY) {
            val dy = y + 0.5f - cy
            for (x in minX..maxX) {
                val dx = x + 0.5f - cx
                // Keep pixels within ~45 degrees above horizontal (|dx| <= -dy * 1.15).
                if (abs(dx) > (-dy) * 1.15f) continue
                val dist = sqrt(dx * dx + dy * dy)
                val cov = (halfT + 0.5f - abs(dist - radius)).coerceIn(0f, 1f)
                if (cov > 0f) blendPixel(image, x, y, r, g, b, alpha * cov)
            }
        }
    }

    private fun fillRectBlend(
        image: RgbaImage,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        r: Float,
        g: Float,
        b: Float,
        alpha: Float,
    ) {
        if (w <= 0 || h <= 0 || alpha <= 0f) return
        val x0 = x.coerceIn(0, image.width)
        val y0 = y.coerceIn(0, image.height)
        val x1 = (x.toLong() + w.toLong()).coerceIn(0L, image.width.toLong()).toInt()
        val y1 = (y.toLong() + h.toLong()).coerceIn(0L, image.height.toLong()).toInt()
        for (py in y0 until y1) {
            for (px in x0 until x1) {
                blendPixel(image, px, py, r, g, b, alpha)
            }
        }
    }

    private fun fillDiscAA(
        image: RgbaImage,
        cx: Float,
        cy: Float,
        radius: Float,
        r: Float,
        g: Float,
        b: Float,
        alpha: Float,
    ) {
        val x0 = floor(cx - radius - 1f).toInt().coerceAtLeast(0)
        val x1 = ceil(cx + radius + 1f).toInt().coerceAtMost(image.width - 1)
        val y0 = floor(cy - radius - 1f).toInt().coerceAtLeast(0)
        val y1 = ceil(cy + radius + 1f).toInt().coerceAtMost(image.height - 1)
        for (py in y0..y1) {
            val dy = py + 0.5f - cy
            for (px in x0..x1) {
                val dx = px + 0.5f - cx
                val d = sqrt(dx * dx + dy * dy)
                val cov = (radius - d + 0.5f).coerceIn(0f, 1f)
                if (cov > 0f) blendPixel(image, px, py, r, g, b, alpha * cov)
            }
        }
    }

    private fun strokeDiscRingAA(
        image: RgbaImage,
        cx: Float,
        cy: Float,
        radius: Float,
        thickness: Float,
        r: Float,
        g: Float,
        b: Float,
        alpha: Float,
    ) {
        val x0 = floor(cx - radius - thickness - 1f).toInt().coerceAtLeast(0)
        val x1 = ceil(cx + radius + thickness + 1f).toInt().coerceAtMost(image.width - 1)
        val y0 = floor(cy - radius - thickness - 1f).toInt().coerceAtLeast(0)
        val y1 = ceil(cy + radius + thickness + 1f).toInt().coerceAtMost(image.height - 1)
        val halfT = thickness / 2f
        for (py in y0..y1) {
            val dy = py + 0.5f - cy
            for (px in x0..x1) {
                val dx = px + 0.5f - cx
                val d = sqrt(dx * dx + dy * dy)
                val cov = (halfT + 0.5f - abs(d - radius)).coerceIn(0f, 1f)
                if (cov > 0f) blendPixel(image, px, py, r, g, b, alpha * cov)
            }
        }
    }

    private fun fillRoundedRectAA(
        image: RgbaImage,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        radius: Float,
        r: Float,
        g: Float,
        b: Float,
        alpha: Float,
    ) {
        if (w <= 0f || h <= 0f || alpha <= 0f) return
        val rad = radius.coerceIn(0f, min(w, h) / 2f)
        val cx = x + w / 2f
        val cy = y + h / 2f
        val hw = w / 2f - rad
        val hh = h / 2f - rad
        val x0 = floor(x - 1f).toInt().coerceAtLeast(0)
        val x1 = ceil(x + w + 1f).toInt().coerceAtMost(image.width - 1)
        val y0 = floor(y - 1f).toInt().coerceAtLeast(0)
        val y1 = ceil(y + h + 1f).toInt().coerceAtMost(image.height - 1)
        for (py in y0..y1) {
            val qy = abs(py + 0.5f - cy) - hh
            for (px in x0..x1) {
                val qx = abs(px + 0.5f - cx) - hw
                val outX = max(qx, 0f)
                val outY = max(qy, 0f)
                val outside = sqrt(outX * outX + outY * outY)
                val inside = min(max(qx, qy), 0f)
                val sdf = outside + inside - rad
                val cov = (0.5f - sdf).coerceIn(0f, 1f)
                if (cov > 0f) blendPixel(image, px, py, r, g, b, alpha * cov)
            }
        }
    }

    private fun blendPixel(image: RgbaImage, x: Int, y: Int, r: Float, g: Float, b: Float, alpha: Float) {
        val srcA = alpha.coerceIn(0f, 1f)
        if (srcA <= 0f) return
        val off = (y * image.width + x) * 4
        val px = image.pixels
        val dstA = (px[off + 3].toInt() and 0xFF) / 255f
        val dstWeight = dstA * (1f - srcA)
        val outA = srcA + dstWeight
        if (outA <= 0f) return
        val curR = px[off].toInt() and 0xFF
        val curG = px[off + 1].toInt() and 0xFF
        val curB = px[off + 2].toInt() and 0xFF
        px[off] = ((r * srcA + curR * dstWeight) / outA).roundToInt().coerceIn(0, 255).toByte()
        px[off + 1] = ((g * srcA + curG * dstWeight) / outA).roundToInt().coerceIn(0, 255).toByte()
        px[off + 2] = ((b * srcA + curB * dstWeight) / outA).roundToInt().coerceIn(0, 255).toByte()
        px[off + 3] = (outA * 255f).roundToInt().coerceIn(0, 255).toByte()
    }
}

private fun fillGrayOpaque(width: Int, height: Int): ByteArray {
    require(width > 0 && height > 0 && width.toLong() <= (MAX_BUFFER_BYTES / 4L) / height.toLong()) {
        "Gray buffer dimensions too large or invalid: ${width}x${height}"
    }
    val out = ByteArray((width.toLong() * height.toLong() * 4L).toInt())
    var i = 0
    while (i < out.size) {
        out[i] = GAP_GRAY
        out[i + 1] = GAP_GRAY
        out[i + 2] = GAP_GRAY
        out[i + 3] = OPAQUE_ALPHA
        i += 4
    }
    return out
}
