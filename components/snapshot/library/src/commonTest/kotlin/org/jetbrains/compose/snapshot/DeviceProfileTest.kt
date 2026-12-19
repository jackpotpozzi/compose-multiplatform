package org.jetbrains.compose.snapshot

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeviceProfileTest {
    @Test
    fun containsAllRequiredPresets() {
        val expectedIds = listOf(
            "desktop", "desktop-hidpi", "desktop-compact", "desktop-wide", "desktop-fhd", "desktop-4k",
            "macos", "windows", "linux",
            "android-phone", "pixel-9", "pixel-9-pro", "android-compact", "android-landscape",
            "android-tablet", "android-fold-closed", "android-fold-open",
            "iphone-16", "iphone-16-pro-max", "ipad-pro-11", "ipad-pro-13",
            "web-desktop", "web-mobile",
        )
        assertEquals(expectedIds.size, DevicePresets.all.size)
        for (id in expectedIds) {
            assertNotNull(DevicePresets.find(id), "Missing preset '$id'")
        }
    }

    @Test
    fun resolvesAliasesCaseInsensitivelyAndNormalizesSeparators() {
        assertEquals(DevicePresets.AndroidPhone, DevicePresets.find("ANDROID"))
        assertEquals(DevicePresets.AndroidPhone, DevicePresets.find("phone"))
        assertEquals(DevicePresets.Pixel9, DevicePresets.find("Pixel 9"))
        assertEquals(DevicePresets.Pixel9, DevicePresets.find("pixel9"))
        assertEquals(DevicePresets.Pixel9Pro, DevicePresets.find("pixel_9_pro"))
        assertEquals(DevicePresets.AndroidTablet, DevicePresets.find("pixel tablet"))
        assertEquals(DevicePresets.AndroidFoldOpen, DevicePresets.find("foldable"))
        assertEquals(DevicePresets.Iphone16, DevicePresets.find("ios_phone"))
        assertEquals(DevicePresets.IpadPro11, DevicePresets.find("iPad"))
        assertNull(DevicePresets.find("nonexistent-device"))
    }

    @Test
    fun parsesCustomDimensionsAndScale() {
        val plain = DevicePresets.parseOrFind("800x600")
        assertEquals(800f, plain.widthDp)
        assertEquals(600f, plain.heightDp)
        assertEquals(1f, plain.scale)
        assertEquals(800, plain.widthPx)
        assertEquals(600, plain.heightPx)

        val scaled = DevicePresets.parseOrFind("412x915@2.625")
        assertEquals(1082, scaled.widthPx)
        assertEquals(2402, scaled.heightPx)
        assertEquals(FormFactor.Custom, scaled.formFactor)

        assertFailsWith<IllegalArgumentException> { DevicePresets.parseOrFind("invalid") }
        assertFailsWith<IllegalArgumentException> { DevicePresets.parseOrFind("800x600@") }
        assertFailsWith<IllegalArgumentException> { DevicePresets.parseOrFind("0x600") }
        assertFailsWith<IllegalArgumentException> { DevicePresets.parseOrFind("0.5x600") }
        assertFailsWith<IllegalArgumentException> { DevicePresets.parseOrFind("600x0.5") }
        assertFailsWith<IllegalArgumentException> { DevicePresets.parseOrFind("800x600@-2") }
        assertFailsWith<IllegalArgumentException> { DevicePresets.parseOrFind("800x600@0.001") }
        assertEquals(0.01f, DevicePresets.parseOrFind("1x1@0.01").scale)
    }

    @Test
    fun roundHelpersNormalizeNegativeZeroAndPreserveHugeValues() {
        val r2 = round2(-0.001)
        assertEquals(0.0, r2)
        assertEquals(Double.POSITIVE_INFINITY, 1.0 / r2)

        val r3 = round3(-0.0001)
        assertEquals(0.0, r3)
        assertEquals(Double.POSITIVE_INFINITY, 1.0 / r3)

        assertEquals(1e20, round2(1e20))
        assertEquals(-1e20, round3(-1e20))
    }

    @Test
    fun exposesFormFactorFlagsHingeAndJson() {
        assertTrue(DevicePresets.Desktop.isDesktop)
        assertTrue(DevicePresets.AndroidPhone.isMobile)
        assertTrue(DevicePresets.AndroidTablet.isTablet)
        assertTrue(DevicePresets.AndroidFoldOpen.isTablet)
        val hinge = DevicePresets.AndroidFoldOpen.hinge
        assertNotNull(hinge)
        assertEquals(337f, hinge.left)
        assertEquals(841f, hinge.height)
        assertTrue(hinge.isVertical)

        val json = DevicePresets.toJson().asArrayOrNull()
        assertNotNull(json)
        assertEquals(DevicePresets.all.size, json.items.size)
        assertEquals("desktop", json.items.first()["id"]?.asStringOrNull())
    }
}
