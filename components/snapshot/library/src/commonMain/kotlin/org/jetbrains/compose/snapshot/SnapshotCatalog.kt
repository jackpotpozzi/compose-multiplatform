package org.jetbrains.compose.snapshot

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.LayoutDirection

/** Named appearance theme passed into snapshot screens via [SnapshotEnv]. */
data class SnapshotTheme(val name: String, val isDark: Boolean) {
    companion object {
        val Dark = SnapshotTheme("dark", isDark = true)
        val Light = SnapshotTheme("light", isDark = false)

        /**
         * Parses a theme name into a [SnapshotTheme].
         * Known dark names (`dark`, `midnight`, `amoled`, `night`) map to `isDark = true`;
         * known light names (`light`, `daylight`, `day`) map to `isDark = false`;
         * custom names preserve [raw] and infer `isDark = false` only when containing a
         * `"light"`, `"day"`, or `"daylight"` token separated by `-`, `_`, space, `/`, or `.`.
         */
        fun parse(raw: String): SnapshotTheme {
            val trimmed = raw.trim()
            require(trimmed.isNotEmpty()) { "Theme name must not be empty" }
            val lower = trimmed.lowercase()
            return when (lower) {
                "dark", "midnight", "amoled", "night" -> SnapshotTheme(trimmed, isDark = true)
                "light", "daylight", "day" -> SnapshotTheme(trimmed, isDark = false)
                else -> {
                    val tokens = lower.split('-', '_', ' ', '/', '.').filter { it.isNotEmpty() }
                    val hasLightToken = tokens.any { it == "light" || it == "day" || it == "daylight" }
                    SnapshotTheme(
                        name = trimmed,
                        isDark = !hasLightToken,
                    )
                }
            }
        }
    }
}

/** System accessibility preferences applied during snapshot capture. */
data class AccessibilityPreferences(
    val reduceMotion: Boolean = false,
    val reduceTransparency: Boolean = false,
    val increaseContrast: Boolean = false,
) {
    fun anyEnabled(): Boolean = reduceMotion || reduceTransparency || increaseContrast

    fun toJson(): JsonValue = jsonObject {
        put("reduceMotion", reduceMotion)
        put("reduceTransparency", reduceTransparency)
        put("increaseContrast", increaseContrast)
    }
}

/** Environment descriptor provided to every snapshot screen composable via receiver and [LocalSnapshotEnv]. */
data class SnapshotEnv(
    val screenId: String,
    val variant: String? = null,
    val device: DeviceProfile = DevicePresets.Desktop,
    val theme: SnapshotTheme = SnapshotTheme.Dark,
    val layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    val fontScale: Float = 1f,
    val locale: String? = null,
    val preferences: AccessibilityPreferences = AccessibilityPreferences(),
    val safeArea: SnapshotInsetsDp = device.safeArea,
    val keyboardInsetDp: Float = 0f,
    val virtualTimeSeconds: Double = 0.0,
    val extraParams: Map<String, String> = emptyMap(),
) {
    val isDesktopFormFactor: Boolean get() = device.isDesktop
    val isMobileFormFactor: Boolean get() = device.isMobile
    val isTabletFormFactor: Boolean get() = device.isTablet
    val isDark: Boolean get() = theme.isDark
}

/** CompositionLocal exposing the active [SnapshotEnv] during headless or live snapshot rendering. */
val LocalSnapshotEnv = staticCompositionLocalOf<SnapshotEnv?> { null }

/** Named configuration override variant belonging to a [SnapshotScreen]. */
data class SnapshotVariant(
    val name: String,
    val theme: SnapshotTheme? = null,
    val device: DeviceProfile? = null,
    val layoutDirection: LayoutDirection? = null,
    val fontScale: Float? = null,
    val locale: String? = null,
    val preferences: AccessibilityPreferences? = null,
    val extraParams: Map<String, String> = emptyMap(),
    val setup: ((SnapshotEnv) -> Unit)? = null,
)

/** Registered snapshot screen / story entry in a [SnapshotCatalog]. */
data class SnapshotScreen(
    val id: String,
    val group: String? = null,
    val title: String = id,
    val description: String? = null,
    val defaultDevice: DeviceProfile = DevicePresets.Desktop,
    val defaultTheme: SnapshotTheme = SnapshotTheme.Dark,
    val supportedDevices: List<DeviceProfile> = emptyList(),
    val variants: List<SnapshotVariant> = emptyList(),
    val tags: Set<String> = emptySet(),
    val settleTimeoutMs: Long = 2_000L,
    val setup: ((SnapshotEnv) -> Unit)? = null,
    val teardown: (() -> Unit)? = null,
    val settleReady: (() -> Boolean)? = null,
    val content: @Composable SnapshotEnv.() -> Unit,
) {
    /** Full slash-qualified path (`"group/id"` when [group] is non-blank, otherwise `"id"`). */
    val fullPath: String get() = if (group.isNullOrBlank()) id else "$group/$id"
}

/** Collection of snapshot screens/stories and catalog-level defaults and hooks. */
class SnapshotCatalog(
    val appName: String,
    val screens: List<SnapshotScreen>,
    val defaultDevice: DeviceProfile = DevicePresets.Desktop,
    val defaultTheme: SnapshotTheme = SnapshotTheme.Dark,
    val globalSetup: ((SnapshotEnv) -> Unit)? = null,
    val globalTeardown: (() -> Unit)? = null,
) {
    /**
     * Finds a screen by exact `id` or `fullPath` (case-insensitive), falling back to a unique
     * slash-boundary suffix match (for example `"Feed"` matches `"Home/Feed"`).
     */
    fun findScreen(query: String): SnapshotScreen? {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()
        screens.firstOrNull { it.fullPath.equals(trimmed, ignoreCase = true) }?.let { return it }
        val idMatches = screens.filter { it.id.equals(trimmed, ignoreCase = true) }
        if (idMatches.size == 1) return idMatches[0]
        if (idMatches.size > 1) return null
        val suffix = "/$lower"
        val matches = screens.filter { it.fullPath.lowercase().endsWith(suffix) }
        return if (matches.size == 1) matches[0] else null
    }

    /**
     * Resolves a variant query on [screen]. Checks case-insensitive exact variant name first,
     * then falls back to a 1-based positive integer index (`"1"`). Returns `null` when
     * [variantQuery] is `null`.
     *
     * @throws IllegalArgumentException if no matching variant exists.
     */
    fun resolveVariant(screen: SnapshotScreen, variantQuery: String?): SnapshotVariant? {
        if (variantQuery == null) return null
        val trimmed = variantQuery.trim()
        if (trimmed.isEmpty()) {
            throw IllegalArgumentException("Variant name must not be empty for screen '${screen.fullPath}'")
        }
        screen.variants.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }?.let { return it }
        val available = if (screen.variants.isEmpty()) {
            "(none)"
        } else {
            screen.variants.mapIndexed { idx, v -> "${idx + 1}:${v.name}" }.joinToString(", ")
        }
        val asIndex = trimmed.toIntOrNull()
        if (asIndex != null) {
            if (asIndex < 1 || asIndex > screen.variants.size) {
                throw IllegalArgumentException(
                    "Variant index '$trimmed' out of range for screen '${screen.fullPath}'. Available: $available"
                )
            }
            return screen.variants[asIndex - 1]
        }
        throw IllegalArgumentException(
            "Unknown variant '$trimmed' for screen '${screen.fullPath}'. Available: $available"
        )
    }

    /** Emits a manifest JSON object compatible with `--list-scenes --json` and `--manifest`. */
    fun toManifestJson(): JsonValue = jsonObject {
        put("appName", appName)
        put("defaultDevice", defaultDevice.id)
        put("defaultTheme", defaultTheme.name)
        putArray("screens") {
            for (screen in screens) {
                addObject {
                    put("id", screen.id)
                    put("group", screen.group)
                    put("fullPath", screen.fullPath)
                    put("title", screen.title)
                    put("description", screen.description)
                    put("defaultDevice", screen.defaultDevice.id)
                    put("defaultTheme", screen.defaultTheme.name)
                    put("settleTimeoutMs", screen.settleTimeoutMs)
                    putArray("supportedDevices") {
                        screen.supportedDevices.forEach { add(it.id) }
                    }
                    putArray("variants") {
                        screen.variants.forEachIndexed { idx, v ->
                            addObject {
                                put("index", idx + 1)
                                put("name", v.name)
                                put("theme", v.theme?.name)
                                put("device", v.device?.id)
                                put("layoutDirection", v.layoutDirection?.name)
                                put("fontScale", v.fontScale?.toDouble())
                                put("locale", v.locale)
                                put("preferences", v.preferences?.toJson())
                                if (v.extraParams.isNotEmpty()) {
                                    putObject("extraParams") {
                                        v.extraParams.forEach { (k, valStr) -> put(k, valStr) }
                                    }
                                }
                            }
                        }
                    }
                    putArray("tags") {
                        screen.tags.forEach { add(it) }
                    }
                }
            }
        }
    }
}

/** DSL builder for [SnapshotCatalog]. */
class SnapshotCatalogBuilder(private val appName: String) {
    var defaultDevice: DeviceProfile = DevicePresets.Desktop
    var defaultTheme: SnapshotTheme = SnapshotTheme.Dark
    private var globalSetupBlock: ((SnapshotEnv) -> Unit)? = null
    private var globalTeardownBlock: (() -> Unit)? = null
    private val screens = ArrayList<SnapshotScreen>()

    fun globalSetup(block: (SnapshotEnv) -> Unit) {
        globalSetupBlock = block
    }

    fun globalTeardown(block: () -> Unit) {
        globalTeardownBlock = block
    }

    fun screen(
        id: String,
        group: String? = null,
        title: String = id,
        description: String? = null,
        defaultDevice: DeviceProfile = this.defaultDevice,
        defaultTheme: SnapshotTheme = this.defaultTheme,
        block: SnapshotScreenBuilder.() -> Unit,
    ) {
        require(id.isNotBlank()) { "Screen id must not be blank" }
        val builder = SnapshotScreenBuilder(
            id = id,
            group = group,
            title = title,
            description = description,
            defaultDevice = defaultDevice,
            defaultTheme = defaultTheme,
        ).apply(block)
        screens.add(builder.build())
    }

    fun simpleScreen(
        id: String,
        group: String? = null,
        title: String = id,
        description: String? = null,
        defaultDevice: DeviceProfile = this.defaultDevice,
        defaultTheme: SnapshotTheme = this.defaultTheme,
        supportedDevices: List<DeviceProfile> = emptyList(),
        variants: List<SnapshotVariant> = emptyList(),
        tags: Set<String> = emptySet(),
        settleTimeoutMs: Long = 2_000L,
        setup: ((SnapshotEnv) -> Unit)? = null,
        teardown: (() -> Unit)? = null,
        settleReady: (() -> Boolean)? = null,
        content: @Composable SnapshotEnv.() -> Unit,
    ) {
        require(id.isNotBlank()) { "Screen id must not be blank" }
        screens.add(
            SnapshotScreen(
                id = id,
                group = group,
                title = title,
                description = description,
                defaultDevice = defaultDevice,
                defaultTheme = defaultTheme,
                supportedDevices = supportedDevices,
                variants = variants,
                tags = tags,
                settleTimeoutMs = settleTimeoutMs,
                setup = setup,
                teardown = teardown,
                settleReady = settleReady,
                content = content,
            )
        )
    }

    internal fun build(): SnapshotCatalog = SnapshotCatalog(
        appName = appName,
        screens = screens.toList(),
        defaultDevice = defaultDevice,
        defaultTheme = defaultTheme,
        globalSetup = globalSetupBlock,
        globalTeardown = globalTeardownBlock,
    )
}

/** DSL builder for a single [SnapshotScreen]. */
class SnapshotScreenBuilder internal constructor(
    private val id: String,
    var group: String?,
    var title: String,
    var description: String?,
    var defaultDevice: DeviceProfile,
    var defaultTheme: SnapshotTheme,
) {
    var supportedDevices: List<DeviceProfile> = emptyList()
    var tags: Set<String> = emptySet()
    var settleTimeoutMs: Long = 2_000L
    private val variants = ArrayList<SnapshotVariant>()
    private var setupBlock: ((SnapshotEnv) -> Unit)? = null
    private var teardownBlock: (() -> Unit)? = null
    private var settleReadyBlock: (() -> Boolean)? = null
    private var contentBlock: (@Composable SnapshotEnv.() -> Unit)? = null

    fun tag(vararg values: String) {
        tags = tags + values.toSet()
    }

    fun variant(
        name: String,
        theme: SnapshotTheme? = null,
        device: DeviceProfile? = null,
        layoutDirection: LayoutDirection? = null,
        fontScale: Float? = null,
        locale: String? = null,
        preferences: AccessibilityPreferences? = null,
        extraParams: Map<String, String> = emptyMap(),
        setup: ((SnapshotEnv) -> Unit)? = null,
    ) {
        require(name.isNotBlank()) { "Variant name must not be blank on screen '$id'" }
        variants.add(
            SnapshotVariant(
                name = name,
                theme = theme,
                device = device,
                layoutDirection = layoutDirection,
                fontScale = fontScale,
                locale = locale,
                preferences = preferences,
                extraParams = extraParams,
                setup = setup,
            )
        )
    }

    fun setup(block: (SnapshotEnv) -> Unit) {
        setupBlock = block
    }

    fun teardown(block: () -> Unit) {
        teardownBlock = block
    }

    fun settleReady(block: () -> Boolean) {
        settleReadyBlock = block
    }

    fun content(block: @Composable SnapshotEnv.() -> Unit) {
        contentBlock = block
    }

    internal fun build(): SnapshotScreen {
        val body = contentBlock
            ?: throw IllegalStateException("Screen '$id' must define a content { ... } block")
        return SnapshotScreen(
            id = id,
            group = group,
            title = title,
            description = description,
            defaultDevice = defaultDevice,
            defaultTheme = defaultTheme,
            supportedDevices = supportedDevices,
            variants = variants.toList(),
            tags = tags,
            settleTimeoutMs = settleTimeoutMs,
            setup = setupBlock,
            teardown = teardownBlock,
            settleReady = settleReadyBlock,
            content = body,
        )
    }
}

/** Creates a [SnapshotCatalog] using the Kotlin DSL. */
fun snapshotCatalog(
    appName: String = "App",
    block: SnapshotCatalogBuilder.() -> Unit,
): SnapshotCatalog = SnapshotCatalogBuilder(appName).apply(block).build()
