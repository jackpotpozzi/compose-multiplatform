package org.jetbrains.compose.snapshot

import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.roundToInt

/** Fully resolved, validated configuration for a single snapshot capture shot. */
data class ResolvedShot(
    val index: Int,
    val screenId: String,
    val variant: String?,
    val device: DeviceProfile,
    val widthDp: Float,
    val heightDp: Float,
    val scale: Float,
    val theme: SnapshotTheme,
    val layoutDirection: LayoutDirection,
    val fontScale: Float,
    val locale: String?,
    val preferences: AccessibilityPreferences,
    val safeArea: SnapshotInsetsDp,
    val keyboardInsetDp: Float,
    val chrome: Boolean,
    val atSeconds: Double,
    val fps: Double,
    val targetFrame: Int,
    val settle: Boolean,
    val maxSettleDurationSeconds: Double,
    val outPath: String?,
    val treePath: String?,
    val treeAtSeconds: List<Double>,
    val a11yAuditPath: String?,
    val stripPath: String?,
    val outDir: String?,
    val frames: Int?,
    val startSeconds: Double,
    val every: Int,
    val cols: Int,
    val crops: List<CropSpec>,
    val scriptPath: String?,
    val scriptEvents: List<ScriptEvent>,
    val diffBaselinePath: String?,
    val diffOutPath: String?,
    val diffThresholdPercent: Double,
    val extraParams: Map<String, String>,
    val hasExplicitAt: Boolean = false,
    val atSpec: String? = null,
    val startSpec: String? = null,
    val treeAtSpecs: List<String> = emptyList(),
) {
    /** Effective device profile reflecting per-shot width, height, scale, and safe-area overrides. */
    val effectiveDevice: DeviceProfile
        get() = device.copy(
            widthDp = widthDp,
            heightDp = heightDp,
            scale = scale,
            safeArea = safeArea,
        )

    /** Builds the [SnapshotEnv] corresponding to this shot at [virtualTimeSeconds]. */
    fun toSnapshotEnv(virtualTimeSeconds: Double = atSeconds): SnapshotEnv = SnapshotEnv(
        screenId = screenId,
        variant = variant,
        device = effectiveDevice,
        theme = theme,
        layoutDirection = layoutDirection,
        fontScale = fontScale,
        locale = locale,
        preferences = preferences,
        safeArea = safeArea,
        keyboardInsetDp = keyboardInsetDp,
        virtualTimeSeconds = virtualTimeSeconds,
        extraParams = extraParams,
    )

    companion object {
        /** Resolves a single shot from parsed CLI arguments against [catalog]. */
        fun fromSingleArgs(args: SnapshotArgs, catalog: SnapshotCatalog): ResolvedShot {
            val screen = resolveScreen(args.scene, catalog)
            val variantObj = catalog.resolveVariant(screen, args.variant)
            val baseDevice = args.device?.let { DevicePresets.parseOrFind(it) }
                ?: variantObj?.device
                ?: screen.defaultDevice
            val widthDp = args.sizeDp?.first ?: baseDevice.widthDp
            val heightDp = args.sizeDp?.second ?: baseDevice.heightDp
            val scale = args.scale ?: baseDevice.scale
            validateDimensionsAndScale(widthDp, heightDp, scale, "CLI args")

            val theme = args.theme?.let { SnapshotTheme.parse(it) }
                ?: variantObj?.theme
                ?: screen.defaultTheme
            val layoutDirection = args.layoutDirection ?: variantObj?.layoutDirection ?: LayoutDirection.Ltr
            val fontScale = args.textScale ?: variantObj?.fontScale ?: 1f
            validateFontScale(fontScale, "CLI args")
            val locale = args.locale ?: variantObj?.locale
            val preferences = args.prefer ?: variantObj?.preferences ?: AccessibilityPreferences()
            val safeArea = args.safeArea ?: baseDevice.safeArea
            val keyboardInsetDp = args.keyboardInsetDp ?: 0f
            validateRange(keyboardInsetDp.toDouble(), 0.0, 4096.0, "keyboardInsetDp", "CLI args")

            val fps = args.fps
            validateFps(fps, "CLI args")
            val hasExplicitAt = args.atSeconds != null || args.atSpec != null
            val atSeconds = args.atSeconds ?: 0.0
            validateAt(atSeconds, "CLI args")
            val targetFrame = computeTargetFrame(atSeconds, fps, "CLI args")
            val maxSettle = args.maxDurationSeconds ?: (screen.settleTimeoutMs / 1000.0).coerceAtLeast(0.5)
            validateAt(maxSettle, "CLI args (maxDuration)")
            val startSeconds = args.startSeconds
            validateAt(startSeconds, "CLI args (start)")
            args.treeAtSeconds.forEach { validateAt(it, "CLI args (tree-at)") }
            require(args.every >= 1) { "CLI args: every must be >= 1, got ${args.every}" }
            require(args.cols >= 1) { "CLI args: cols must be >= 1, got ${args.cols}" }
            args.frames?.let { require(it >= 0) { "CLI args: frames must be >= 0, got $it" } }

            val params = LinkedHashMap<String, String>()
            variantObj?.extraParams?.let { params.putAll(it) }
            params.putAll(args.params)

            return ResolvedShot(
                index = 0,
                screenId = screen.fullPath,
                variant = variantObj?.name,
                device = baseDevice,
                widthDp = widthDp,
                heightDp = heightDp,
                scale = scale,
                theme = theme,
                layoutDirection = layoutDirection,
                fontScale = fontScale,
                locale = locale,
                preferences = preferences,
                safeArea = safeArea,
                keyboardInsetDp = keyboardInsetDp,
                chrome = args.chrome,
                atSeconds = atSeconds,
                fps = fps,
                targetFrame = targetFrame,
                settle = args.settle,
                maxSettleDurationSeconds = maxSettle,
                outPath = args.snap,
                treePath = args.treePath,
                treeAtSeconds = args.treeAtSeconds,
                a11yAuditPath = args.a11yAuditPath,
                stripPath = args.stripPath,
                outDir = args.outDir,
                frames = args.frames,
                startSeconds = startSeconds,
                every = args.every,
                cols = args.cols,
                crops = args.crops,
                scriptPath = args.scriptPath,
                scriptEvents = emptyList(),
                diffBaselinePath = args.diffBaselineDir,
                diffOutPath = args.diffOutDir,
                diffThresholdPercent = args.diffThresholdPercent,
                extraParams = params,
                hasExplicitAt = hasExplicitAt,
                atSpec = args.atSpec,
                startSpec = args.startSpec,
                treeAtSpecs = args.treeAtSpecs,
            )
        }
    }
}

/**
 * Parses and validates `--plan` JSON documents (either top-level array `[ ... ]` or
 * `{"defaults": { ... }, "shots": [ ... ]}`), expanding paired `at`/`out` arrays stably
 * sorted ascending by timestamp so forward stepping reuses mounted screens.
 */
object SnapshotPlanParser {
    const val MAX_PLAN_FPS: Double = 10_000.0
    const val MAX_PLAN_FRAMES: Double = 1_000_000.0
    const val MAX_AT_SECONDS: Double = 86_400.0
    const val MIN_TEXT_SCALE: Float = 0.25f
    const val MAX_TEXT_SCALE: Float = 5.0f

    private val KNOWN_SHOT_KEYS: Set<String> = setOf(
        "screen", "scene", "story", "variant", "device", "size", "scale", "theme",
        "rtl", "layout_direction", "layoutDirection", "locale",
        "text_scale", "textScale", "font_scale", "fontScale",
        "prefer", "safe_area", "safeArea",
        "keyboard_inset", "keyboardInset", "keyboard_inset_dp", "keyboardInsetDp",
        "chrome", "at", "out", "fps", "settle",
        "max_duration", "maxDuration",
        "tree", "tree_at", "treeAt",
        "a11y_audit", "a11yAudit",
        "strip", "out_dir", "outDir",
        "frames", "start", "every", "cols",
        "crop", "crops", "script",
        "diff_baseline", "diffBaseline",
        "diff_out", "diffOut",
        "diff_threshold", "diffThreshold",
        "params",
    )

    private val KNOWN_ENVELOPE_KEYS: Set<String> = setOf("defaults", "shots")

    /**
     * Parses [jsonText] and validates every shot, screen ID, variant, device, and numeric bound
     * upfront before any rendering starts.
     */
    fun parse(
        jsonText: String,
        cliDefaults: SnapshotArgs,
        catalog: SnapshotCatalog,
    ): List<ResolvedShot> {
        val root = JsonParser.parse(jsonText)
        val defaultsObj: JsonValue.JsonObject?
        val shotsArray: List<JsonValue>

        when (root) {
            is JsonValue.JsonArray -> {
                defaultsObj = null
                shotsArray = root.items
            }
            is JsonValue.JsonObject -> {
                for (key in root.entries.keys) {
                    if (key !in KNOWN_ENVELOPE_KEYS) {
                        throw IllegalArgumentException(
                            "Plan JSON object has unknown top-level field '$key' (expected 'defaults' or 'shots')"
                        )
                    }
                }
                defaultsObj = optField(root, "defaults")?.let {
                    it.asObjectOrNull() ?: throw IllegalArgumentException("Plan 'defaults' must be a JSON object")
                }
                if (defaultsObj != null) {
                    validateKeys("defaults", defaultsObj)
                }
                val rawShots = optField(root, "shots")
                    ?: throw IllegalArgumentException("Plan JSON object must contain a non-empty 'shots' array")
                shotsArray = rawShots.asArrayOrNull()?.items
                    ?: throw IllegalArgumentException("Plan 'shots' field must be an array")
            }
            else -> throw IllegalArgumentException(
                "Plan JSON must be a non-empty array of shot objects or {\"defaults\": {...}, \"shots\": [...]}"
            )
        }

        if (shotsArray.isEmpty()) {
            throw IllegalArgumentException("Plan JSON must contain at least one shot")
        }

        val defaults = defaultsObj?.let { parseFields("defaults", it, allowPairedArrays = false) } ?: ParsedFields()
        val resolved = ArrayList<ResolvedShot>(shotsArray.size)
        for ((idx, item) in shotsArray.withIndex()) {
            val obj = item.asObjectOrNull()
                ?: throw IllegalArgumentException("shot #$idx: expected a JSON object")
            val label = "shot #$idx"
            validateKeys(label, obj)
            val fields = parseFields(label, obj, allowPairedArrays = true)

            // Handle paired at/out arrays (stable ascending sort by `at` matches Rune's plan/parse.rs).
            val rawAt = optField(obj, "at")
            val rawOut = optField(obj, "out")

            if (rawAt is JsonValue.JsonArray && rawOut is JsonValue.JsonArray) {
                val times = rawAt.items
                val paths = rawOut.items
                if (times.isEmpty()) {
                    throw IllegalArgumentException("$label: 'at' array must not be empty")
                }
                if (times.size != paths.size) {
                    throw IllegalArgumentException(
                        "$label: 'at' array length (${times.size}) must match 'out' array length (${paths.size})"
                    )
                }
                val pairs = ArrayList<Pair<Pair<Double?, String?>, String>>(times.size)
                var allNumeric = true
                for (j in times.indices) {
                    val (secs, specStr) = parseTimeSpecValue("$label (at[$j])", times[j])
                    if (secs == null) allNumeric = false
                    val path = parsePathValue("$label (out[$j])", paths[j])
                    pairs.add((secs to specStr) to path)
                }
                // Stable ascending sort by numeric timestamp when all entries are plain seconds.
                if (allNumeric) {
                    pairs.sortBy { it.first.first!! }
                }
                for ((atPair, path) in pairs) {
                    resolved.add(
                        buildShot(
                            idx = idx,
                            label = label,
                            shot = fields,
                            defaults = defaults,
                            cli = cliDefaults,
                            catalog = catalog,
                            overrideAt = atPair.first,
                            overrideAtSpec = atPair.second,
                            overrideOut = path,
                        )
                    )
                }
            } else if (rawAt is JsonValue.JsonArray) {
                throw IllegalArgumentException(
                    "$label: when 'at' is an array, 'out' must be an array of the same length"
                )
            } else if (rawOut is JsonValue.JsonArray) {
                throw IllegalArgumentException(
                    "$label: 'out' array requires a matching 'at' array of the same length"
                )
            } else {
                resolved.add(
                    buildShot(
                        idx = idx,
                        label = label,
                        shot = fields,
                        defaults = defaults,
                        cli = cliDefaults,
                        catalog = catalog,
                        overrideAt = null,
                        overrideAtSpec = null,
                        overrideOut = null,
                    )
                )
            }
        }
        return resolved
    }

    private fun validateKeys(label: String, obj: JsonValue.JsonObject) {
        for (key in obj.entries.keys) {
            if (key !in KNOWN_SHOT_KEYS) {
                throw IllegalArgumentException("$label: unknown field '$key'")
            }
        }
    }

    private class ParsedFields(
        var screenQuery: String? = null,
        var variantQuery: String? = null,
        var deviceSpec: String? = null,
        var sizeDp: Pair<Float, Float>? = null,
        var scale: Float? = null,
        var themeName: String? = null,
        var layoutDirection: LayoutDirection? = null,
        var locale: String? = null,
        var fontScale: Float? = null,
        var prefer: AccessibilityPreferences? = null,
        var safeArea: SnapshotInsetsDp? = null,
        var keyboardInsetDp: Float? = null,
        var chrome: Boolean? = null,
        var atSeconds: Double? = null,
        var atSpec: String? = null,
        var outPath: String? = null,
        var fps: Double? = null,
        var settle: Boolean? = null,
        var maxDurationSeconds: Double? = null,
        var treePath: String? = null,
        var treeAtSeconds: List<Double>? = null,
        var treeAtSpecs: List<String>? = null,
        var a11yAuditPath: String? = null,
        var stripPath: String? = null,
        var outDir: String? = null,
        var frames: Int? = null,
        var startSeconds: Double? = null,
        var startSpec: String? = null,
        var every: Int? = null,
        var cols: Int? = null,
        var crops: List<CropSpec>? = null,
        var scriptPath: String? = null,
        var diffBaselinePath: String? = null,
        var diffOutPath: String? = null,
        var diffThresholdPercent: Double? = null,
        var params: Map<String, String>? = null,
    )

    private fun singleAliasField(
        label: String,
        obj: JsonValue.JsonObject,
        vararg aliases: String,
    ): Pair<String, JsonValue>? {
        val present = aliases.filter { optField(obj, it) != null }
        if (present.size > 1) {
            throw IllegalArgumentException(
                "$label: conflicting duplicate alias fields ${present.joinToString { "'$it'" }}; specify only one"
            )
        }
        if (present.isEmpty()) return null
        val key = present[0]
        return key to optField(obj, key)!!
    }

    private fun parseFields(
        label: String,
        obj: JsonValue.JsonObject,
        allowPairedArrays: Boolean,
    ): ParsedFields {
        val f = ParsedFields()
        singleAliasField(label, obj, "screen", "scene", "story")?.let { (key, value) ->
            f.screenQuery = parseNonEmptyString(label, key, value)
        }
        optField(obj, "variant")?.let { v ->
            f.variantQuery = parseVariantValue(label, v)
        }
        optField(obj, "device")?.let { v ->
            val spec = parseNonEmptyString(label, "device", v)
            // Validate upfront.
            DevicePresets.parseOrFind(spec)
            f.deviceSpec = spec
        }
        optField(obj, "size")?.let { v ->
            f.sizeDp = parseSizeValue(label, v)
        }
        optField(obj, "scale")?.let { v ->
            val s = v.asDoubleOrNull()?.toFloat()
                ?: throw IllegalArgumentException("$label: 'scale' must be a finite number in [0.01, 16]")
            if (!s.isFinite() || s < 0.01f || s > 16f) {
                throw IllegalArgumentException("$label: 'scale' must be in [0.01, 16], got $s")
            }
            f.scale = s
        }
        optField(obj, "theme")?.let { v ->
            f.themeName = parseNonEmptyString(label, "theme", v)
        }
        val rtlVal = optField(obj, "rtl")
        val ldEntry = singleAliasField(label, obj, "layout_direction", "layoutDirection")
        if (rtlVal != null && ldEntry != null) {
            throw IllegalArgumentException("$label: specify either 'rtl' or 'layout_direction', not both")
        }
        if (rtlVal != null) {
            val isRtl = rtlVal.asBoolOrNull()
                ?: throw IllegalArgumentException("$label: 'rtl' must be a boolean")
            f.layoutDirection = if (isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr
        } else if (ldEntry != null) {
            val raw = ldEntry.second.asStringOrNull()?.trim()?.lowercase()
                ?: throw IllegalArgumentException("$label: '${ldEntry.first}' must be 'rtl' or 'ltr'")
            f.layoutDirection = when (raw) {
                "rtl" -> LayoutDirection.Rtl
                "ltr" -> LayoutDirection.Ltr
                else -> throw IllegalArgumentException("$label: '${ldEntry.first}' must be 'rtl' or 'ltr', got '$raw'")
            }
        }
        optField(obj, "locale")?.let { v ->
            f.locale = parseNonEmptyString(label, "locale", v)
        }
        singleAliasField(label, obj, "text_scale", "textScale", "font_scale", "fontScale")?.let { (key, value) ->
            val ts = value.asDoubleOrNull()?.toFloat()
                ?: throw IllegalArgumentException("$label: '$key' must be a finite number")
            validateFontScale(ts, label)
            f.fontScale = ts
        }
        optField(obj, "prefer")?.let { v ->
            f.prefer = parsePreferValue(v, "$label 'prefer'")
        }
        singleAliasField(label, obj, "safe_area", "safeArea")?.let { (_, v) ->
            f.safeArea = parseSafeAreaValue(v, "$label 'safe_area'")
        }
        singleAliasField(label, obj, "keyboard_inset", "keyboardInset", "keyboard_inset_dp", "keyboardInsetDp")?.let { (key, value) ->
            val kb = value.asDoubleOrNull()?.toFloat()
                ?: throw IllegalArgumentException("$label: '$key' must be a finite number >= 0")
            validateRange(kb.toDouble(), 0.0, 4096.0, key, label)
            f.keyboardInsetDp = kb
        }
        optField(obj, "chrome")?.let { v ->
            f.chrome = v.asBoolOrNull() ?: throw IllegalArgumentException("$label: 'chrome' must be a boolean")
        }
        optField(obj, "at")?.let { v ->
            if (v is JsonValue.JsonArray) {
                if (!allowPairedArrays) {
                    throw IllegalArgumentException("$label: 'at' array is not allowed in defaults")
                }
            } else {
                val (secs, specStr) = parseTimeSpecValue(label, v)
                f.atSeconds = secs
                f.atSpec = specStr
            }
        }
        optField(obj, "out")?.let { v ->
            if (v is JsonValue.JsonArray) {
                if (!allowPairedArrays) {
                    throw IllegalArgumentException("$label: 'out' array is not allowed in defaults")
                }
            } else {
                f.outPath = parsePathValue(label, v)
            }
        }
        optField(obj, "fps")?.let { v ->
            val fps = v.asDoubleOrNull()
                ?: throw IllegalArgumentException("$label: 'fps' must be a finite number in (0, $MAX_PLAN_FPS]")
            validateFps(fps, label)
            f.fps = fps
        }
        optField(obj, "settle")?.let { v ->
            f.settle = v.asBoolOrNull() ?: throw IllegalArgumentException("$label: 'settle' must be a boolean")
        }
        singleAliasField(label, obj, "max_duration", "maxDuration")?.let { (key, v) ->
            val d = v.asDoubleOrNull()
                ?: throw IllegalArgumentException("$label: '$key' must be a finite number in [0, $MAX_AT_SECONDS]")
            validateAt(d, label)
            f.maxDurationSeconds = d
        }
        optField(obj, "tree")?.let { v ->
            f.treePath = parsePathValue(label, v)
        }
        singleAliasField(label, obj, "tree_at", "treeAt")?.let { (key, v) ->
            val items = when (v) {
                is JsonValue.JsonArray -> v.items
                else -> listOf(v)
            }
            val secsList = ArrayList<Double>()
            val specList = ArrayList<String>(items.size)
            items.forEachIndexed { j, item ->
                val (secs, specStr) = parseTimeSpecValue("$label ($key[$j])", item)
                if (secs != null) {
                    secsList.add(secs)
                    specList.add(secs.toString())
                } else {
                    specList.add(specStr!!)
                }
            }
            f.treeAtSeconds = secsList
            f.treeAtSpecs = specList
        }
        singleAliasField(label, obj, "a11y_audit", "a11yAudit")?.let { (_, v) ->
            f.a11yAuditPath = parsePathValue(label, v)
        }
        optField(obj, "strip")?.let { v ->
            f.stripPath = parsePathValue(label, v)
        }
        singleAliasField(label, obj, "out_dir", "outDir")?.let { (_, v) ->
            f.outDir = parsePathValue(label, v)
        }
        optField(obj, "frames")?.let { v ->
            val n = v.asIntOrNull() ?: throw IllegalArgumentException("$label: 'frames' must be an integer")
            if (n < 0 || n > 1_000_000) throw IllegalArgumentException("$label: 'frames' must be in [0, 1000000], got $n")
            f.frames = n
        }
        optField(obj, "start")?.let { v ->
            val (secs, specStr) = parseTimeSpecValue("$label (start)", v)
            f.startSeconds = secs
            f.startSpec = specStr
        }
        optField(obj, "every")?.let { v ->
            val n = v.asIntOrNull() ?: throw IllegalArgumentException("$label: 'every' must be an integer")
            if (n < 1 || n > 100_000) throw IllegalArgumentException("$label: 'every' must be in [1, 100000], got $n")
            f.every = n
        }
        optField(obj, "cols")?.let { v ->
            val n = v.asIntOrNull() ?: throw IllegalArgumentException("$label: 'cols' must be an integer")
            if (n < 1 || n > 1024) throw IllegalArgumentException("$label: 'cols' must be in [1, 1024], got $n")
            f.cols = n
        }
        val cropsList = ArrayList<CropSpec>()
        optField(obj, "crop")?.let { v ->
            if (v is JsonValue.JsonArray && v.items.isNotEmpty() && v.items[0] !is JsonValue.JsonNumber) {
                v.items.forEachIndexed { j, item -> cropsList.add(parseCropValue(item, "$label 'crop[$j]'")) }
            } else {
                cropsList.add(parseCropValue(v, "$label 'crop'"))
            }
        }
        optField(obj, "crops")?.let { v ->
            val arr = v.asArrayOrNull() ?: throw IllegalArgumentException("$label: 'crops' must be an array")
            arr.items.forEachIndexed { j, item -> cropsList.add(parseCropValue(item, "$label 'crops[$j]'")) }
        }
        if (cropsList.isNotEmpty()) {
            f.crops = cropsList
        }
        optField(obj, "script")?.let { v ->
            f.scriptPath = parsePathValue(label, v)
        }
        singleAliasField(label, obj, "diff_baseline", "diffBaseline")?.let { (_, v) ->
            f.diffBaselinePath = parsePathValue(label, v)
        }
        singleAliasField(label, obj, "diff_out", "diffOut")?.let { (_, v) ->
            f.diffOutPath = parsePathValue(label, v)
        }
        singleAliasField(label, obj, "diff_threshold", "diffThreshold")?.let { (key, v) ->
            val pct = v.asDoubleOrNull()
                ?: throw IllegalArgumentException("$label: '$key' must be a number in [0, 100]")
            validateRange(pct, 0.0, 100.0, key, label)
            f.diffThresholdPercent = pct
        }
        optField(obj, "params")?.let { v ->
            val pObj = v.asObjectOrNull() ?: throw IllegalArgumentException("$label: 'params' must be a JSON object")
            val map = LinkedHashMap<String, String>()
            for ((k, pv) in pObj.entries) {
                map[k] = when (pv) {
                    is JsonValue.JsonString -> pv.value
                    is JsonValue.JsonBool -> pv.value.toString()
                    is JsonValue.JsonNumber -> if (pv.isInt) pv.longValue.toString() else pv.value.toString()
                    JsonValue.JsonNull -> throw IllegalArgumentException(
                        "$label: params.$k must not be null (expected a string, number, or boolean)"
                    )
                    else -> throw IllegalArgumentException("$label: params.$k must be a string, number, or boolean")
                }
            }
            f.params = map
        }
        return f
    }

    private fun buildShot(
        idx: Int,
        label: String,
        shot: ParsedFields,
        defaults: ParsedFields,
        cli: SnapshotArgs,
        catalog: SnapshotCatalog,
        overrideAt: Double?,
        overrideAtSpec: String?,
        overrideOut: String?,
    ): ResolvedShot {
        val screenQuery = shot.screenQuery ?: defaults.screenQuery ?: cli.scene
            ?: throw IllegalArgumentException("$label: missing required 'screen' / 'scene' / 'story' field")
        val screen = catalog.findScreen(screenQuery)
            ?: throw IllegalArgumentException(
                "$label: unknown screen '$screenQuery'. Available: ${catalog.screens.joinToString { it.fullPath }}"
            )
        val variantQuery = shot.variantQuery ?: defaults.variantQuery ?: cli.variant
        val variantObj = catalog.resolveVariant(screen, variantQuery)

        val deviceSpec = shot.deviceSpec ?: defaults.deviceSpec ?: cli.device
        val baseDevice = deviceSpec?.let { DevicePresets.parseOrFind(it) }
            ?: variantObj?.device
            ?: screen.defaultDevice
        val sizeDp = shot.sizeDp ?: defaults.sizeDp ?: cli.sizeDp
        val widthDp = sizeDp?.first ?: baseDevice.widthDp
        val heightDp = sizeDp?.second ?: baseDevice.heightDp
        val scale = shot.scale ?: defaults.scale ?: cli.scale ?: baseDevice.scale
        validateDimensionsAndScale(widthDp, heightDp, scale, label)

        val theme = (shot.themeName ?: defaults.themeName ?: cli.theme)?.let { SnapshotTheme.parse(it) }
            ?: variantObj?.theme
            ?: screen.defaultTheme
        val layoutDirection = shot.layoutDirection
            ?: defaults.layoutDirection
            ?: cli.layoutDirection
            ?: variantObj?.layoutDirection
            ?: LayoutDirection.Ltr
        val fontScale = shot.fontScale
            ?: defaults.fontScale
            ?: cli.textScale
            ?: variantObj?.fontScale
            ?: 1f
        validateFontScale(fontScale, label)
        val locale = shot.locale ?: defaults.locale ?: cli.locale ?: variantObj?.locale
        val preferences = shot.prefer
            ?: defaults.prefer
            ?: cli.prefer
            ?: variantObj?.preferences
            ?: AccessibilityPreferences()
        val safeArea = shot.safeArea ?: defaults.safeArea ?: cli.safeArea ?: baseDevice.safeArea
        val keyboardInsetDp = shot.keyboardInsetDp ?: defaults.keyboardInsetDp ?: cli.keyboardInsetDp ?: 0f
        val chrome = shot.chrome ?: defaults.chrome ?: cli.chrome

        val fps = shot.fps ?: defaults.fps ?: cli.fps
        validateFps(fps, label)
        val effectiveAtSpec = when {
            overrideAt != null -> null
            overrideAtSpec != null -> overrideAtSpec
            shot.atSeconds != null -> null
            shot.atSpec != null -> shot.atSpec
            defaults.atSeconds != null -> null
            defaults.atSpec != null -> defaults.atSpec
            cli.atSeconds != null -> null
            else -> cli.atSpec
        }
        val hasExplicitAt = overrideAt != null ||
            overrideAtSpec != null ||
            shot.atSeconds != null ||
            shot.atSpec != null ||
            defaults.atSeconds != null ||
            defaults.atSpec != null ||
            cli.atSeconds != null ||
            cli.atSpec != null
        val atSeconds = if (effectiveAtSpec != null) {
            0.0
        } else {
            overrideAt ?: shot.atSeconds ?: defaults.atSeconds ?: cli.atSeconds ?: 0.0
        }
        validateAt(atSeconds, label)
        val targetFrame = computeTargetFrame(atSeconds, fps, label)
        val settle = shot.settle ?: defaults.settle ?: cli.settle
        val maxSettle = shot.maxDurationSeconds
            ?: defaults.maxDurationSeconds
            ?: cli.maxDurationSeconds
            ?: (screen.settleTimeoutMs / 1000.0).coerceAtLeast(0.5)

        val outPath = overrideOut ?: shot.outPath ?: defaults.outPath
        val treePath = shot.treePath ?: defaults.treePath
        val treeAt = shot.treeAtSeconds ?: defaults.treeAtSeconds ?: cli.treeAtSeconds
        val treeAtSpecs = shot.treeAtSpecs ?: defaults.treeAtSpecs ?: cli.treeAtSpecs
        val effectiveStartSpec = when {
            shot.startSeconds != null -> null
            shot.startSpec != null -> shot.startSpec
            defaults.startSeconds != null -> null
            defaults.startSpec != null -> defaults.startSpec
            else -> cli.startSpec
        }
        val a11yAuditPath = shot.a11yAuditPath ?: defaults.a11yAuditPath
        val stripPath = shot.stripPath ?: defaults.stripPath
        val outDir = shot.outDir ?: defaults.outDir

        if (outPath == null && treePath == null && a11yAuditPath == null && stripPath == null && outDir == null) {
            throw IllegalArgumentException(
                "$label: missing output field ('out', 'tree', 'a11y_audit', 'strip', or 'out_dir')"
            )
        }

        val mergedParams = LinkedHashMap<String, String>()
        variantObj?.extraParams?.let { mergedParams.putAll(it) }
        mergedParams.putAll(cli.params)
        defaults.params?.let { mergedParams.putAll(it) }
        shot.params?.let { mergedParams.putAll(it) }

        return ResolvedShot(
            index = idx,
            screenId = screen.fullPath,
            variant = variantObj?.name,
            device = baseDevice,
            widthDp = widthDp,
            heightDp = heightDp,
            scale = scale,
            theme = theme,
            layoutDirection = layoutDirection,
            fontScale = fontScale,
            locale = locale,
            preferences = preferences,
            safeArea = safeArea,
            keyboardInsetDp = keyboardInsetDp,
            chrome = chrome,
            atSeconds = atSeconds,
            fps = fps,
            targetFrame = targetFrame,
            settle = settle,
            maxSettleDurationSeconds = maxSettle,
            outPath = outPath,
            treePath = treePath,
            treeAtSeconds = treeAt,
            a11yAuditPath = a11yAuditPath,
            stripPath = stripPath,
            outDir = outDir,
            frames = shot.frames ?: defaults.frames ?: cli.frames,
            startSeconds = if (effectiveStartSpec != null) {
                0.0
            } else {
                shot.startSeconds ?: defaults.startSeconds ?: cli.startSeconds
            },
            every = shot.every ?: defaults.every ?: cli.every,
            cols = shot.cols ?: defaults.cols ?: cli.cols,
            crops = shot.crops ?: defaults.crops ?: cli.crops,
            scriptPath = shot.scriptPath ?: defaults.scriptPath ?: cli.scriptPath,
            scriptEvents = emptyList(),
            diffBaselinePath = shot.diffBaselinePath ?: defaults.diffBaselinePath ?: cli.diffBaselineDir,
            diffOutPath = shot.diffOutPath ?: defaults.diffOutPath ?: cli.diffOutDir,
            diffThresholdPercent = shot.diffThresholdPercent ?: defaults.diffThresholdPercent ?: cli.diffThresholdPercent,
            extraParams = mergedParams,
            hasExplicitAt = hasExplicitAt,
            atSpec = effectiveAtSpec,
            startSpec = effectiveStartSpec,
            treeAtSpecs = treeAtSpecs,
        )
    }

    private fun parseNonEmptyString(label: String, field: String, value: JsonValue): String {
        val s = value.asStringOrNull()
            ?: throw IllegalArgumentException("$label: '$field' must be a non-empty string")
        if (s.trim().isEmpty()) {
            throw IllegalArgumentException("$label: '$field' must not be empty")
        }
        return s.trim()
    }

    private fun parsePathValue(label: String, value: JsonValue): String {
        val s = value.asStringOrNull()
            ?: throw IllegalArgumentException("$label: path must be a non-empty string")
        if (s.isBlank() || s.indexOf('\u0000') >= 0) {
            throw IllegalArgumentException("$label: path must be non-empty and must not contain NUL bytes")
        }
        return s
    }

    private fun parseVariantValue(label: String, value: JsonValue): String {
        value.asStringOrNull()?.let { s ->
            if (s.trim().isEmpty()) throw IllegalArgumentException("$label: 'variant' must not be empty")
            return s.trim()
        }
        value.asIntOrNull()?.let { n ->
            if (n >= 1) return n.toString()
        }
        throw IllegalArgumentException("$label: 'variant' must be a non-empty string or positive integer (>= 1)")
    }

    private fun parseSizeValue(label: String, value: JsonValue): Pair<Float, Float> {
        value.asStringOrNull()?.let { s ->
            return SnapshotArgs.parseSizeDp(s)
        }
        val arr = value.asArrayOrNull()
        if (arr != null && arr.items.size == 2) {
            val w = arr.items[0].asDoubleOrNull()?.toFloat()
            val h = arr.items[1].asDoubleOrNull()?.toFloat()
            if (w != null && h != null && w.isFinite() && h.isFinite() && w >= 1f && h >= 1f && w <= 16_384f && h <= 16_384f) {
                return w to h
            }
        }
        throw IllegalArgumentException("$label: 'size' must be 'WxH' or [width, height], both finite numbers in [1, 16384]")
    }

    private fun parseTimeSpecValue(label: String, value: JsonValue): Pair<Double?, String?> {
        value.asDoubleOrNull()?.let { secs ->
            validateAt(secs, label)
            return secs to null
        }
        val rawStr = value.asStringOrNull()
            ?: throw IllegalArgumentException(
                "$label: timestamp must be a finite number in [0, $MAX_AT_SECONDS] or a script mark expression"
            )
        return when (val parsed = SnapshotTimeSpec.parse(rawStr, label)) {
            is SnapshotTimeSpec.Seconds -> parsed.value to null
            is SnapshotTimeSpec.MarkOffset -> null to rawStr.trim()
        }
    }
}

private fun resolveScreen(query: String?, catalog: SnapshotCatalog): SnapshotScreen {
    if (catalog.screens.isEmpty()) {
        throw IllegalArgumentException("SnapshotCatalog '${catalog.appName}' has no registered screens")
    }
    if (query == null) {
        return catalog.screens.first()
    }
    return catalog.findScreen(query)
        ?: throw IllegalArgumentException(
            "Unknown screen '$query'. Available: ${catalog.screens.joinToString { it.fullPath }}"
        )
}

private fun validateDimensionsAndScale(widthDp: Float, heightDp: Float, scale: Float, label: String) {
    if (!widthDp.isFinite() || widthDp < 1f || widthDp > 16_384f) {
        throw IllegalArgumentException("$label: widthDp must be in [1, 16384], got $widthDp")
    }
    if (!heightDp.isFinite() || heightDp < 1f || heightDp > 16_384f) {
        throw IllegalArgumentException("$label: heightDp must be in [1, 16384], got $heightDp")
    }
    if (!scale.isFinite() || scale < 0.01f || scale > 16f) {
        throw IllegalArgumentException("$label: scale must be in [0.01, 16], got $scale")
    }
}

private fun validateFontScale(fontScale: Float, label: String) {
    if (!fontScale.isFinite() || fontScale < SnapshotPlanParser.MIN_TEXT_SCALE || fontScale > SnapshotPlanParser.MAX_TEXT_SCALE) {
        throw IllegalArgumentException(
            "$label: text_scale must be in [${SnapshotPlanParser.MIN_TEXT_SCALE}, ${SnapshotPlanParser.MAX_TEXT_SCALE}], got $fontScale"
        )
    }
}

private fun validateFps(fps: Double, label: String) {
    if (!fps.isFinite() || fps <= 0.0 || fps > SnapshotPlanParser.MAX_PLAN_FPS) {
        throw IllegalArgumentException(
            "$label: fps must be a finite number in (0, ${SnapshotPlanParser.MAX_PLAN_FPS}], got $fps"
        )
    }
}

private fun validateAt(atSeconds: Double, label: String) {
    if (!atSeconds.isFinite() || atSeconds < 0.0 || atSeconds > SnapshotPlanParser.MAX_AT_SECONDS) {
        throw IllegalArgumentException(
            "$label: timestamp must be a finite number in [0, ${SnapshotPlanParser.MAX_AT_SECONDS}], got $atSeconds"
        )
    }
}

private fun validateRange(value: Double, min: Double, max: Double, field: String, label: String) {
    if (!value.isFinite() || value < min || value > max) {
        throw IllegalArgumentException("$label: '$field' must be in [$min, $max], got $value")
    }
}

private fun computeTargetFrame(atSeconds: Double, fps: Double, label: String): Int {
    val frames = atSeconds * fps
    if (!frames.isFinite() || frames < 0.0 || frames > SnapshotPlanParser.MAX_PLAN_FRAMES) {
        throw IllegalArgumentException(
            "$label: at ($atSeconds s) * fps ($fps) exceeds the ${SnapshotPlanParser.MAX_PLAN_FRAMES.toInt()} frame limit"
        )
    }
    return frames.roundToInt()
}
