package org.jetbrains.compose.snapshot

import kotlin.math.roundToInt

/** Device form-factor classification used for defaults such as touch target size and chrome. */
enum class FormFactor {
    Desktop,
    AndroidPhone,
    AndroidTablet,
    AndroidFoldable,
    IosPhone,
    IosTablet,
    WebDesktop,
    WebMobile,
    Custom,
}

/** Optional simulated system chrome overlaid when `--chrome` is enabled. */
enum class ChromeStyle {
    None,
    Android,
    Ios,
    MacOs,
    Windows,
}

/** Safe-area or system-bar insets expressed in density-independent pixels (dp). */
data class SnapshotInsetsDp(
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f,
    val left: Float = 0f,
) {
    fun toJson(): JsonValue = jsonObject {
        put("top", round2(top))
        put("right", round2(right))
        put("bottom", round2(bottom))
        put("left", round2(left))
    }

    companion object {
        val Zero = SnapshotInsetsDp()
    }
}

/** Display hinge / fold feature rectangle in dp for foldable form factors. */
data class DisplayHingeDp(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
    val isVertical: Boolean = true,
    val isSeparating: Boolean = false,
) {
    fun toJson(): JsonValue = jsonObject {
        put("left", round2(left))
        put("top", round2(top))
        put("width", round2(width))
        put("height", round2(height))
        put("isVertical", isVertical)
        put("isSeparating", isSeparating)
    }
}

/** Full viewport, density, safe-area, and chrome specification for a target device. */
data class DeviceProfile(
    val id: String,
    val displayName: String,
    val formFactor: FormFactor,
    val widthDp: Float,
    val heightDp: Float,
    val scale: Float,
    val safeArea: SnapshotInsetsDp = SnapshotInsetsDp.Zero,
    val chromeStyle: ChromeStyle = ChromeStyle.None,
    val isTouch: Boolean = formFactor != FormFactor.Desktop && formFactor != FormFactor.WebDesktop,
    val hinge: DisplayHingeDp? = null,
    val aliases: List<String> = emptyList(),
) {
    val widthPx: Int get() = (widthDp * scale).roundToInt().coerceAtLeast(1)
    val heightPx: Int get() = (heightDp * scale).roundToInt().coerceAtLeast(1)
    val isDesktop: Boolean get() = formFactor == FormFactor.Desktop || formFactor == FormFactor.WebDesktop
    val isMobile: Boolean get() = formFactor == FormFactor.AndroidPhone || formFactor == FormFactor.IosPhone || formFactor == FormFactor.WebMobile
    val isTablet: Boolean get() = formFactor == FormFactor.AndroidTablet || formFactor == FormFactor.AndroidFoldable || formFactor == FormFactor.IosTablet

    fun toJson(): JsonValue = jsonObject {
        put("id", id)
        put("displayName", displayName)
        put("formFactor", formFactor.name)
        put("widthDp", round2(widthDp))
        put("heightDp", round2(heightDp))
        put("scale", scale.toDouble())
        put("widthPx", widthPx)
        put("heightPx", heightPx)
        put("safeArea", safeArea.toJson())
        put("chromeStyle", chromeStyle.name)
        put("isTouch", isTouch)
        put("hinge", hinge?.toJson())
        putArray("aliases") { aliases.forEach { add(it) } }
    }
}

/** Built-in device presets spanning Desktop, Android, iOS, Tablet, Foldable, and Web. */
object DevicePresets {
    // Desktop
    val Desktop = DeviceProfile(
        id = "desktop",
        displayName = "Desktop (1280x840 @ 1x)",
        formFactor = FormFactor.Desktop,
        widthDp = 1280f,
        heightDp = 840f,
        scale = 1f,
        chromeStyle = ChromeStyle.Windows,
    )

    val DesktopHiDpi = DeviceProfile(
        id = "desktop-hidpi",
        displayName = "Desktop HiDPI (1280x840 @ 2x)",
        formFactor = FormFactor.Desktop,
        widthDp = 1280f,
        heightDp = 840f,
        scale = 2f,
        chromeStyle = ChromeStyle.Windows,
    )

    val DesktopCompact = DeviceProfile(
        id = "desktop-compact",
        displayName = "Desktop Compact (900x640 @ 1x)",
        formFactor = FormFactor.Desktop,
        widthDp = 900f,
        heightDp = 640f,
        scale = 1f,
        chromeStyle = ChromeStyle.Windows,
    )

    val DesktopWide = DeviceProfile(
        id = "desktop-wide",
        displayName = "Desktop Wide (1440x900 @ 2x)",
        formFactor = FormFactor.Desktop,
        widthDp = 1440f,
        heightDp = 900f,
        scale = 2f,
        chromeStyle = ChromeStyle.Windows,
    )

    val DesktopFhd = DeviceProfile(
        id = "desktop-fhd",
        displayName = "Desktop FHD (1920x1080 @ 1x)",
        formFactor = FormFactor.Desktop,
        widthDp = 1920f,
        heightDp = 1080f,
        scale = 1f,
        chromeStyle = ChromeStyle.Windows,
    )

    val Desktop4k = DeviceProfile(
        id = "desktop-4k",
        displayName = "Desktop 4K (1920x1080 @ 2x)",
        formFactor = FormFactor.Desktop,
        widthDp = 1920f,
        heightDp = 1080f,
        scale = 2f,
        chromeStyle = ChromeStyle.Windows,
    )

    val MacOs = DeviceProfile(
        id = "macos",
        displayName = "macOS (1440x900 @ 2x)",
        formFactor = FormFactor.Desktop,
        widthDp = 1440f,
        heightDp = 900f,
        scale = 2f,
        chromeStyle = ChromeStyle.MacOs,
    )

    val Windows = DeviceProfile(
        id = "windows",
        displayName = "Windows (1280x840 @ 1.25x)",
        formFactor = FormFactor.Desktop,
        widthDp = 1280f,
        heightDp = 840f,
        scale = 1.25f,
        chromeStyle = ChromeStyle.Windows,
    )

    val Linux = DeviceProfile(
        id = "linux",
        displayName = "Linux (1280x840 @ 1x)",
        formFactor = FormFactor.Desktop,
        widthDp = 1280f,
        heightDp = 840f,
        scale = 1f,
        chromeStyle = ChromeStyle.None,
    )

    // Android
    val AndroidPhone = DeviceProfile(
        id = "android-phone",
        displayName = "Android Phone (412x915 @ 2.625x)",
        formFactor = FormFactor.AndroidPhone,
        widthDp = 412f,
        heightDp = 915f,
        scale = 2.625f,
        safeArea = SnapshotInsetsDp(top = 36f, bottom = 24f),
        chromeStyle = ChromeStyle.Android,
        aliases = listOf("android", "phone"),
    )

    val Pixel9 = DeviceProfile(
        id = "pixel-9",
        displayName = "Pixel 9 (412x915 @ 2.625x)",
        formFactor = FormFactor.AndroidPhone,
        widthDp = 412f,
        heightDp = 915f,
        scale = 2.625f,
        safeArea = SnapshotInsetsDp(top = 36f, bottom = 24f),
        chromeStyle = ChromeStyle.Android,
        aliases = listOf("pixel9"),
    )

    val Pixel9Pro = DeviceProfile(
        id = "pixel-9-pro",
        displayName = "Pixel 9 Pro (428x952 @ 3x)",
        formFactor = FormFactor.AndroidPhone,
        widthDp = 428f,
        heightDp = 952f,
        scale = 3f,
        safeArea = SnapshotInsetsDp(top = 40f, bottom = 24f),
        chromeStyle = ChromeStyle.Android,
        aliases = listOf("pixel9pro"),
    )

    val AndroidCompact = DeviceProfile(
        id = "android-compact",
        displayName = "Android Compact (360x800 @ 2x)",
        formFactor = FormFactor.AndroidPhone,
        widthDp = 360f,
        heightDp = 800f,
        scale = 2f,
        safeArea = SnapshotInsetsDp(top = 28f, bottom = 20f),
        chromeStyle = ChromeStyle.Android,
    )

    val AndroidLandscape = DeviceProfile(
        id = "android-landscape",
        displayName = "Android Landscape (915x412 @ 2.625x)",
        formFactor = FormFactor.AndroidPhone,
        widthDp = 915f,
        heightDp = 412f,
        scale = 2.625f,
        safeArea = SnapshotInsetsDp(left = 36f, bottom = 16f),
        chromeStyle = ChromeStyle.Android,
    )

    val AndroidTablet = DeviceProfile(
        id = "android-tablet",
        displayName = "Android Tablet (1280x800 @ 2x)",
        formFactor = FormFactor.AndroidTablet,
        widthDp = 1280f,
        heightDp = 800f,
        scale = 2f,
        safeArea = SnapshotInsetsDp(top = 24f, bottom = 24f),
        chromeStyle = ChromeStyle.Android,
        aliases = listOf("pixel-tablet", "tablet"),
    )

    val AndroidFoldClosed = DeviceProfile(
        id = "android-fold-closed",
        displayName = "Android Fold Closed (360x840 @ 2.625x)",
        formFactor = FormFactor.AndroidPhone,
        widthDp = 360f,
        heightDp = 840f,
        scale = 2.625f,
        safeArea = SnapshotInsetsDp(top = 32f, bottom = 24f),
        chromeStyle = ChromeStyle.Android,
    )

    val AndroidFoldOpen = DeviceProfile(
        id = "android-fold-open",
        displayName = "Android Fold Open (674x841 @ 2.625x)",
        formFactor = FormFactor.AndroidFoldable,
        widthDp = 674f,
        heightDp = 841f,
        scale = 2.625f,
        safeArea = SnapshotInsetsDp(top = 28f, bottom = 24f),
        chromeStyle = ChromeStyle.Android,
        hinge = DisplayHingeDp(
            left = 337f,
            top = 0f,
            width = 0f,
            height = 841f,
            isVertical = true,
            isSeparating = false,
        ),
        aliases = listOf("android-fold", "foldable"),
    )

    // iOS & Web
    val Iphone16 = DeviceProfile(
        id = "iphone-16",
        displayName = "iPhone 16 (393x852 @ 3x)",
        formFactor = FormFactor.IosPhone,
        widthDp = 393f,
        heightDp = 852f,
        scale = 3f,
        safeArea = SnapshotInsetsDp(top = 59f, bottom = 34f),
        chromeStyle = ChromeStyle.Ios,
        aliases = listOf("ios-phone", "iphone"),
    )

    val Iphone16ProMax = DeviceProfile(
        id = "iphone-16-pro-max",
        displayName = "iPhone 16 Pro Max (440x956 @ 3x)",
        formFactor = FormFactor.IosPhone,
        widthDp = 440f,
        heightDp = 956f,
        scale = 3f,
        safeArea = SnapshotInsetsDp(top = 62f, bottom = 34f),
        chromeStyle = ChromeStyle.Ios,
    )

    val IpadPro11 = DeviceProfile(
        id = "ipad-pro-11",
        displayName = "iPad Pro 11 (834x1194 @ 2x)",
        formFactor = FormFactor.IosTablet,
        widthDp = 834f,
        heightDp = 1194f,
        scale = 2f,
        safeArea = SnapshotInsetsDp(top = 24f, bottom = 20f),
        chromeStyle = ChromeStyle.Ios,
        aliases = listOf("ipad", "ios-tablet"),
    )

    val IpadPro13 = DeviceProfile(
        id = "ipad-pro-13",
        displayName = "iPad Pro 13 (1032x1376 @ 2x)",
        formFactor = FormFactor.IosTablet,
        widthDp = 1032f,
        heightDp = 1376f,
        scale = 2f,
        safeArea = SnapshotInsetsDp(top = 24f, bottom = 20f),
        chromeStyle = ChromeStyle.Ios,
    )

    val WebDesktop = DeviceProfile(
        id = "web-desktop",
        displayName = "Web Desktop (1440x900 @ 2x)",
        formFactor = FormFactor.WebDesktop,
        widthDp = 1440f,
        heightDp = 900f,
        scale = 2f,
        chromeStyle = ChromeStyle.None,
    )

    val WebMobile = DeviceProfile(
        id = "web-mobile",
        displayName = "Web Mobile (390x844 @ 3x)",
        formFactor = FormFactor.WebMobile,
        widthDp = 390f,
        heightDp = 844f,
        scale = 3f,
        chromeStyle = ChromeStyle.None,
    )

    /** All built-in presets in display order. */
    val all: List<DeviceProfile> = listOf(
        Desktop,
        DesktopHiDpi,
        DesktopCompact,
        DesktopWide,
        DesktopFhd,
        Desktop4k,
        MacOs,
        Windows,
        Linux,
        AndroidPhone,
        Pixel9,
        Pixel9Pro,
        AndroidCompact,
        AndroidLandscape,
        AndroidTablet,
        AndroidFoldClosed,
        AndroidFoldOpen,
        Iphone16,
        Iphone16ProMax,
        IpadPro11,
        IpadPro13,
        WebDesktop,
        WebMobile,
    )

    /**
     * Looks up a preset by [id] or alias, case-insensitively, normalizing spaces and underscores
     * to hyphens.
     */
    fun find(name: String): DeviceProfile? {
        val norm = normalizePresetName(name)
        if (norm.isEmpty()) return null
        return all.firstOrNull { profile ->
            normalizePresetName(profile.id) == norm ||
                profile.aliases.any { normalizePresetName(it) == norm }
        }
    }

    /**
     * Resolves a preset name or explicit `"WxH"` / `"WxH@scale"` specification.
     *
     * @throws IllegalArgumentException if [spec] does not match a known preset or valid dimensions.
     */
    fun parseOrFind(spec: String): DeviceProfile {
        val trimmed = spec.trim()
        if (trimmed.isEmpty()) {
            throw IllegalArgumentException("Device specification must not be empty")
        }
        find(trimmed)?.let { return it }

        val atIdx = trimmed.indexOf('@')
        val sizePart = if (atIdx >= 0) trimmed.substring(0, atIdx).trim() else trimmed
        val scalePart = if (atIdx >= 0) trimmed.substring(atIdx + 1).trim() else null
        if (scalePart != null && scalePart.isEmpty()) {
            throw IllegalArgumentException("Invalid device spec '$spec': missing scale after '@'")
        }
        val (w, h) = parseDimensionsOrNull(sizePart)
            ?: throw IllegalArgumentException(
                "Unknown device '$spec'. Expected a preset ID (${all.joinToString { it.id }}) or WxH[@scale]"
            )
        val scale = if (scalePart != null) {
            scalePart.toFloatOrNull()?.takeIf { it.isFinite() && it >= 0.01f && it <= 16f }
                ?: throw IllegalArgumentException(
                    "Invalid scale '$scalePart' in device spec '$spec': expected a finite number in [0.01, 16]"
                )
        } else {
            1f
        }
        val scaleLabel = if (scale % 1f == 0f) scale.toInt().toString() else scale.toString()
        val id = "${formatDim(w)}x${formatDim(h)}@${scaleLabel}"
        return DeviceProfile(
            id = id,
            displayName = "Custom ($id)",
            formFactor = FormFactor.Custom,
            widthDp = w,
            heightDp = h,
            scale = scale,
            chromeStyle = ChromeStyle.None,
            isTouch = false,
        )
    }

    /** Serializes all built-in presets as a JSON array. */
    fun toJson(): JsonValue = jsonArray {
        all.forEach { add(it.toJson()) }
    }

    private fun normalizePresetName(raw: String): String {
        val trimmed = raw.trim().lowercase()
        if (trimmed.isEmpty()) return ""
        val sb = StringBuilder(trimmed.length)
        var prevDash = false
        for (c in trimmed) {
            if (c == ' ' || c == '_' || c == '-') {
                if (!prevDash && sb.isNotEmpty()) {
                    sb.append('-')
                    prevDash = true
                }
            } else {
                sb.append(c)
                prevDash = false
            }
        }
        if (sb.isNotEmpty() && sb[sb.length - 1] == '-') {
            sb.setLength(sb.length - 1)
        }
        return sb.toString()
    }

    private fun parseDimensionsOrNull(raw: String): Pair<Float, Float>? {
        val sepIdx = raw.indexOfAny(charArrayOf('x', 'X', '×'))
        if (sepIdx <= 0 || sepIdx >= raw.length - 1) return null
        if (raw.indexOfAny(charArrayOf('x', 'X', '×'), sepIdx + 1) >= 0) return null
        val w = raw.substring(0, sepIdx).trim().toFloatOrNull() ?: return null
        val h = raw.substring(sepIdx + 1).trim().toFloatOrNull() ?: return null
        if (!w.isFinite() || !h.isFinite() || w < 1f || h < 1f || w > 16_384f || h > 16_384f) {
            return null
        }
        return w to h
    }

    private fun formatDim(v: Float): String = if (v % 1f == 0f) v.toInt().toString() else v.toString()
}

internal fun round2(v: Float): Double = round2(v.toDouble())

internal fun round2(v: Double): Double {
    if (!v.isFinite()) return 0.0
    if (kotlin.math.abs(v) > 1e15) return if (v == 0.0) 0.0 else v
    val r = kotlin.math.round(v * 100.0) / 100.0
    return if (r == 0.0) 0.0 else r
}

internal fun round3(v: Double): Double {
    if (!v.isFinite()) return 0.0
    if (kotlin.math.abs(v) > 1e15) return if (v == 0.0) 0.0 else v
    val r = kotlin.math.round(v * 1000.0) / 1000.0
    return if (r == 0.0) 0.0 else r
}
