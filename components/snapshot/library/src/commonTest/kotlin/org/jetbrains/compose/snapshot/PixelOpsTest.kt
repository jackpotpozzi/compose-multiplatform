package org.jetbrains.compose.snapshot

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PixelOpsTest {
    private fun solidImage(w: Int, h: Int, r: Int, g: Int, b: Int, a: Int = 255): RgbaImage {
        val px = ByteArray(w * h * 4)
        var i = 0
        while (i < px.size) {
            px[i] = r.toByte()
            px[i + 1] = g.toByte()
            px[i + 2] = b.toByte()
            px[i + 3] = a.toByte()
            i += 4
        }
        return RgbaImage(w, h, px)
    }

    @Test
    fun clampsRectAndRejectsInvalidBuffer() {
        assertEquals(PixelRect(0, 0, 10, 10), PixelRect(-5, -5, 15, 15).clampedTo(20, 20))
        assertNull(PixelRect(25, 0, 10, 10).clampedTo(20, 20))
        assertNull(PixelRect(0, 0, 0, 10).clampedTo(20, 20))
        assertFailsWith<IllegalArgumentException> {
            RgbaImage(2, 2, ByteArray(4))
        }
    }

    @Test
    fun cropsPadsTilesAndComposesStrip() {
        val src = solidImage(10, 10, 10, 20, 30)
        // Paint pixel (2, 3) bright green
        val greenOff = (3 * 10 + 2) * 4
        src.pixels[greenOff] = 0
        src.pixels[greenOff + 1] = 255.toByte()
        src.pixels[greenOff + 2] = 0

        val cropped = cropRgba(src, PixelRect(2, 3, 4, 4))
        assertEquals(4, cropped.width)
        assertEquals(4, cropped.height)
        assertEquals(255, cropped.pixels[1].toInt() and 0xFF)

        val padded = padRgba(src, PixelRect(-1, -1, 4, 4))
        assertEquals(4, padded.width)
        // (-1, -1) maps to transparent zero.
        assertEquals(0, padded.pixels[3].toInt() and 0xFF)
        // (1, 1) inside padded corresponds to (0, 0) in src.
        val mapped = (1 * 4 + 1) * 4
        assertEquals(10, padded.pixels[mapped].toInt() and 0xFF)
        assertEquals(255, padded.pixels[mapped + 3].toInt() and 0xFF)

        val tile = composeFrameTile(src, listOf(PixelRect(0, 0, 4, 2), PixelRect(0, 2, 6, 3)), gapPx = 2)
        assertEquals(6, tile.width)
        assertEquals(7, tile.height)
        // Row 2 is inside the gap -> opaque gray (128, 128, 128, 255).
        val gapOff = (2 * 6) * 4
        assertEquals(128, tile.pixels[gapOff].toInt() and 0xFF)

        val strip = composeStrip(listOf(cropped, cropped, cropped), cols = 2, gapPx = 2)
        assertEquals(10, strip.width) // 2*4 + 2
        assertEquals(10, strip.height) // 2*4 + 2
    }

    @Test
    fun diffsIdenticalModifiedAndMismatchedImages() {
        val base = solidImage(4, 4, 100, 100, 100)
        val same = solidImage(4, 4, 101, 100, 99) // delta = 1 <= tolerance 2
        val pass = diffImages(base, same, thresholdPercent = 0.0, channelTolerance = 2)
        assertTrue(pass.passed)
        assertEquals(0, pass.diffPixels)
        assertNotNull(pass.diffImage)

        val changed = base.copyOf()
        changed.pixels[0] = 255.toByte()
        val fail = diffImages(base, changed, thresholdPercent = 0.0, channelTolerance = 2)
        assertFalse(fail.passed)
        assertEquals(1, fail.diffPixels)
        assertEquals(155, fail.maxChannelDelta)
        assertEquals(6.25, fail.diffPercent)

        val smaller = solidImage(2, 4, 100, 100, 100)
        val mismatch = diffImages(base, smaller, thresholdPercent = 100.0)
        assertFalse(mismatch.passed)
        assertEquals(8, mismatch.diffPixels)
    }

    @Test
    fun chromePainterDrawsForEachStyle() {
        val androidImg = solidImage(412, 915, 20, 20, 24)
        val beforeAndroid = androidImg.copyOf()
        val androidWarnings = SystemChromePainter.paintChrome(androidImg, DevicePresets.AndroidPhone.copy(scale = 1f), isDark = true)
        assertTrue(androidWarnings.isEmpty())
        assertTrue(!androidImg.pixels.contentEquals(beforeAndroid.pixels))

        val iosImg = solidImage(393, 852, 240, 240, 245)
        val beforeIos = iosImg.copyOf()
        val iosWarnings = SystemChromePainter.paintChrome(iosImg, DevicePresets.Iphone16.copy(scale = 1f), isDark = false)
        assertTrue(iosWarnings.isEmpty())
        assertTrue(!iosImg.pixels.contentEquals(beforeIos.pixels))

        val macImg = solidImage(400, 200, 30, 30, 34)
        val macWarnings = SystemChromePainter.paintChrome(macImg, DevicePresets.MacOs.copy(scale = 1f), isDark = true)
        assertTrue(macWarnings.isEmpty())
        // Center of red close traffic light at (18, 14) should be reddish.
        val redOff = (14 * 400 + 18) * 4
        assertEquals(255, macImg.pixels[redOff].toInt() and 0xFF)
        assertEquals(95, macImg.pixels[redOff + 1].toInt() and 0xFF)
        assertEquals(86, macImg.pixels[redOff + 2].toInt() and 0xFF)

        val tiny = solidImage(4, 4, 0, 0, 0)
        val tinyWarnings = SystemChromePainter.paintChrome(tiny, DevicePresets.MacOs.copy(scale = 1f), isDark = true)
        assertTrue(tinyWarnings.isNotEmpty())
    }

    @Test
    fun fromDpRoundedOutAvoidsFloatEpsilonInflation() {
        // In Float, 0.1f + 0.2f == 0.30000000447034836; times 10 is 3.0000000447, which should stay 3, not 4.
        val exact = PixelRect.fromDpRoundedOut(0f, 0f, 0.1f + 0.2f, 0.1f + 0.2f, scale = 10f, maxW = 100, maxH = 100)
        assertEquals(PixelRect(0, 0, 3, 3), exact)

        val shifted = PixelRect.fromDpRoundedOut(0.1f, 0.1f, 0.2f, 0.2f, scale = 10f, maxW = 100, maxH = 100)
        assertEquals(PixelRect(1, 1, 2, 2), shifted)

        // Genuine fractional pixels still round outward.
        val fractional = PixelRect.fromDpRoundedOut(10f, 10f, 20f, 20f, scale = 2.625f, maxW = 200, maxH = 200)
        assertEquals(PixelRect(26, 26, 53, 53), fractional)
    }

    @Test
    fun guardsOverflowInStripFrameTileAndBuffers() {
        val tiny = solidImage(2, 2, 10, 20, 30)
        assertFailsWith<IllegalArgumentException> {
            composeStrip(listOf(tiny, tiny), cols = 2, gapPx = Int.MAX_VALUE)
        }
        assertFailsWith<IllegalArgumentException> {
            composeFrameTile(tiny, listOf(PixelRect(0, 0, 2, 2), PixelRect(0, 0, 2, 2)), gapPx = Int.MAX_VALUE)
        }
        assertFailsWith<IllegalArgumentException> {
            padRgba(tiny, PixelRect(0, 0, Int.MAX_VALUE, Int.MAX_VALUE))
        }
    }

    @Test
    fun diffsFullyTransparentPixelsAsIdenticalRegardlessOfRgbNoise() {
        val a = solidImage(2, 2, 255, 0, 0, a = 0)
        val b = solidImage(2, 2, 0, 255, 128, a = 0)
        val diff = diffImages(a, b, thresholdPercent = 0.0, channelTolerance = 0)
        assertTrue(diff.passed)
        assertEquals(0, diff.diffPixels)
        assertEquals(0, diff.maxChannelDelta)

        // Alpha difference still counts.
        b.pixels[3] = 1
        val alphaDiff = diffImages(a, b, thresholdPercent = 0.0, channelTolerance = 0)
        assertFalse(alphaDiff.passed)
        assertEquals(1, alphaDiff.diffPixels)
    }

    @Test
    fun chromeBlendPreservesTransparencyAndAvoidsOverlapAndBatterySquashing() {
        // Translucent Android status bar over a transparent image must not turn opaque black.
        val transparent = solidImage(412, 915, 0, 0, 0, a = 0)
        val warnings = SystemChromePainter.paintChrome(transparent, DevicePresets.AndroidPhone.copy(scale = 1f), isDark = true)
        assertTrue(warnings.isEmpty())
        val topBarPixelAlpha = transparent.pixels[(0 * 412 + 0) * 4 + 3].toInt() and 0xFF
        assertTrue(topBarPixelAlpha in 1..254, "Expected translucent alpha, got $topBarPixelAlpha")

        // iPhone 16 @3x battery charge bar should be properly proportioned (not squashed to 2px).
        val iphone3x = solidImage(DevicePresets.Iphone16.widthPx, DevicePresets.Iphone16.heightPx, 245, 245, 250)
        val ios3xWarnings = SystemChromePainter.paintChrome(iphone3x, DevicePresets.Iphone16, isDark = false)
        assertTrue(ios3xWarnings.isEmpty(), "Unexpected warnings: $ios3xWarnings")
        // Verify dark pixels appear in status bar region and charge bar has vertical span > 2px.
        val rightEdge = iphone3x.width - (26f * 3f).toInt()
        val batMidX = rightEdge - (22f * 3f).toInt() / 2
        var darkRows = 0
        for (y in 0 until 177) {
            val off = (y * iphone3x.width + batMidX) * 4
            if ((iphone3x.pixels[off].toInt() and 0xFF) < 100) darkRows++
        }
        assertTrue(darkRows >= 20, "Expected well-proportioned battery height @3x, got $darkRows dark rows")

        // Narrow Android viewport emits warning instead of overlapping clock with icons.
        val narrow = solidImage(80, 200, 30, 30, 30)
        val narrowWarnings = SystemChromePainter.paintChrome(narrow, DevicePresets.AndroidPhone.copy(scale = 1f), isDark = true)
        assertTrue(narrowWarnings.isNotEmpty())

        // Short iOS topDp scales Dynamic Island cleanly without throwing or overflowing topPx.
        val shortTop = solidImage(393, 200, 240, 240, 240)
        val shortTopWarnings = SystemChromePainter.paintChrome(
            shortTop,
            DevicePresets.Iphone16.copy(scale = 1f, safeArea = SnapshotInsetsDp(top = 12f, bottom = 10f)),
            isDark = false,
        )
        assertTrue(shortTopWarnings.isEmpty())
    }
}
