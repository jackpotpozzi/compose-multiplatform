package org.jetbrains.compose.snapshot

import androidx.compose.ui.unit.LayoutDirection

/** Argument arity for a CLI flag declared in [SnapshotArgs.FLAGS]. */
sealed class FlagValue {
    data object None : FlagValue()
    data class Required(val placeholder: String) : FlagValue()
    data class Optional(val placeholder: String) : FlagValue()
}

/** Metadata descriptor for one supported CLI flag, used to generate `--help` text. */
data class FlagSpec(
    val name: String,
    val short: String? = null,
    val value: FlagValue = FlagValue.None,
    val description: String,
    val repeatable: Boolean = false,
)

/** Crop target specification parsed from `--crop` or plan JSON. */
sealed class CropSpec {
    /** Crop to the bounds of a semantics node matching `testTag`, `path`, or label. */
    data class ByKey(val key: String) : CropSpec()

    /** Crop to an explicit rectangle in logical dp `[x, y, width, height]`. */
    data class ByRectDp(
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
    ) : CropSpec()
}

/** Parsed command-line configuration for headless snapshot capture, listing, and inspection. */
data class SnapshotArgs(
    val snap: String? = null,
    val plan: String? = null,
    val scene: String? = null,
    val variant: String? = null,
    val device: String? = null,
    val sizeDp: Pair<Float, Float>? = null,
    val scale: Float? = null,
    val theme: String? = null,
    val layoutDirection: LayoutDirection? = null,
    val locale: String? = null,
    val textScale: Float? = null,
    val prefer: AccessibilityPreferences? = null,
    val safeArea: SnapshotInsetsDp? = null,
    val keyboardInsetDp: Float? = null,
    val chrome: Boolean = false,
    val atSeconds: Double? = null,
    val settle: Boolean = false,
    val fps: Double = 60.0,
    val frames: Int? = null,
    val startSeconds: Double = 0.0,
    val every: Int = 1,
    val maxDurationSeconds: Double? = null,
    val outDir: String? = null,
    val stripPath: String? = null,
    val cols: Int = 6,
    val crops: List<CropSpec> = emptyList(),
    val treePath: String? = null,
    val treeAtSeconds: List<Double> = emptyList(),
    val a11yAuditPath: String? = null,
    val scriptPath: String? = null,
    val manifestPath: String? = null,
    val diffBaselineDir: String? = null,
    val diffOutDir: String? = null,
    val diffThresholdPercent: Double = 0.0,
    val listScenes: Boolean = false,
    val listDevices: Boolean = false,
    val json: Boolean = false,
    val inspectSocket: String? = null,
    val params: Map<String, String> = emptyMap(),
    val help: Boolean = false,
    val extraArgs: List<String> = emptyList(),
    val atSpec: String? = null,
    val startSpec: String? = null,
    val treeAtSpecs: List<String> = emptyList(),
) {
    /** True when the caller invoked a headless snapshot/listing/help command rather than the interactive app. */
    val isHeadlessCommand: Boolean
        get() = snap != null ||
            plan != null ||
            treePath != null ||
            a11yAuditPath != null ||
            stripPath != null ||
            outDir != null ||
            scriptPath != null ||
            manifestPath != null ||
            listScenes ||
            listDevices ||
            help

    companion object {
        const val MAX_SECONDS: Double = 86_400.0
        const val MAX_FPS: Double = 10_000.0
        const val MIN_TEXT_SCALE: Float = 0.25f
        const val MAX_TEXT_SCALE: Float = 5.0f

        /** Authoritative flag table driving both documentation and [helpText]. */
        val FLAGS: List<FlagSpec> = listOf(
            FlagSpec("--snap", value = FlagValue.Required("OUT.png"), description = "Capture a single frame to PNG"),
            FlagSpec("--plan", value = FlagValue.Required("FILE.json|-"), description = "Execute a batch capture plan from file or stdin ('-')"),
            FlagSpec("--scene", value = FlagValue.Required("ID"), description = "Screen/scene/story ID or full path (aliases: --screen, --story)"),
            FlagSpec("--variant", value = FlagValue.Required("NAME|INDEX"), description = "Variant name or 1-based index"),
            FlagSpec("--device", value = FlagValue.Required("ID|WxH[@SCALE]"), description = "Device preset ID or custom WxH[@scale]"),
            FlagSpec("--size", value = FlagValue.Required("WxH"), description = "Viewport size in dp (overrides device size)"),
            FlagSpec("--scale", value = FlagValue.Required("N"), description = "Pixel density scale factor"),
            FlagSpec("--theme", value = FlagValue.Required("NAME"), description = "Theme name (dark, light, amoled, midnight, ...)"),
            FlagSpec("--rtl", description = "Force right-to-left layout direction"),
            FlagSpec("--ltr", description = "Force left-to-right layout direction"),
            FlagSpec("--locale", value = FlagValue.Required("TAG"), description = "BCP-47 locale tag"),
            FlagSpec("--text-scale", value = FlagValue.Required("N"), description = "Font scale factor in [0.25, 5.0]"),
            FlagSpec("--prefer", value = FlagValue.Required("PREFS"), description = "Comma-separated: reduce-motion,reduce-transparency,increase-contrast"),
            FlagSpec("--safe-area", value = FlagValue.Required("T,R,B,L"), description = "Safe-area insets in dp (T,R,B,L or uniform N)"),
            FlagSpec("--keyboard-inset", value = FlagValue.Required("DP"), description = "Simulated IME/keyboard bottom inset in dp"),
            FlagSpec("--chrome", description = "Paint simulated system chrome (status bar, Dynamic Island, traffic lights)"),
            FlagSpec("--at", value = FlagValue.Required("SEC|MARK[+/-SEC]"), description = "Virtual capture timestamp in seconds or script mark expression"),
            FlagSpec("--settle", description = "Advance virtual clock until animations/layout settle"),
            FlagSpec("--fps", value = FlagValue.Required("N"), description = "Virtual clock frame rate (default: 60)"),
            FlagSpec("--frames", value = FlagValue.Required("N"), description = "Number of frames to capture for --out / --strip"),
            FlagSpec("--start", value = FlagValue.Required("SEC|MARK[+/-SEC]"), description = "Start timestamp or script mark expression for frame sequence capture"),
            FlagSpec("--every", value = FlagValue.Required("K"), description = "Capture every Kth frame (default: 1)"),
            FlagSpec("--max-duration", value = FlagValue.Required("SEC"), description = "Maximum settle/script virtual duration in seconds"),
            FlagSpec("--out", value = FlagValue.Required("DIR"), description = "Output directory for frame sequence PNGs"),
            FlagSpec("--strip", value = FlagValue.Required("OUT.png"), description = "Tile captured frames into a contact-sheet filmstrip PNG"),
            FlagSpec("--cols", value = FlagValue.Required("N"), description = "Column count for --strip (default: 6)"),
            FlagSpec("--crop", value = FlagValue.Required("KEY|x,y,w,h"), description = "Crop by semantics key/path or dp rect", repeatable = true),
            FlagSpec("--tree", value = FlagValue.Required("OUT.json"), description = "Write merged/unmerged semantics tree JSON"),
            FlagSpec("--tree-at", value = FlagValue.Required("SEC|MARK[+/-SEC]"), description = "Additional virtual timestamps or script marks for semantics dumps", repeatable = true),
            FlagSpec("--a11y-audit", value = FlagValue.Required("OUT.json"), description = "Write accessibility audit report JSON"),
            FlagSpec("--script", value = FlagValue.Required("FILE.json"), description = "Replay deterministic scripted input JSON"),
            FlagSpec("--manifest", value = FlagValue.Required("OUT.json"), description = "Write catalog manifest JSON"),
            FlagSpec("--diff-baseline", value = FlagValue.Required("DIR"), description = "Baseline image directory/file for visual diffing"),
            FlagSpec("--diff-out", value = FlagValue.Required("DIR"), description = "Output directory/file for diff highlight PNGs"),
            FlagSpec("--diff-threshold", value = FlagValue.Required("PCT"), description = "Max allowed differing pixel percentage in [0, 100]"),
            FlagSpec("--list-scenes", description = "List registered screens and variants (aliases: --list-stories, --list-screens)"),
            FlagSpec("--list-devices", description = "List built-in device presets"),
            FlagSpec("--json", description = "Emit machine-readable JSON output"),
            FlagSpec("--inspect-socket", value = FlagValue.Required("PATH"), description = "Start live JSON-RPC inspect server at PATH"),
            FlagSpec("--param", value = FlagValue.Required("KEY=VALUE"), description = "Pass extra screen parameter", repeatable = true),
            FlagSpec("--help", short = "-h", description = "Print this help message"),
        )

        /**
         * Parses CLI arguments supporting both `--flag value` and `--flag=value`.
         * Unrecognized flags and positional arguments are preserved in [extraArgs].
         *
         * @throws IllegalArgumentException if a known snapshot flag has a missing or invalid value.
         */
        fun parse(args: Array<String>): SnapshotArgs {
            var snap: String? = null
            var plan: String? = null
            var scene: String? = null
            var variant: String? = null
            var device: String? = null
            var sizeDp: Pair<Float, Float>? = null
            var scale: Float? = null
            var theme: String? = null
            var layoutDirection: LayoutDirection? = null
            var sawRtl = false
            var sawLtr = false
            var locale: String? = null
            var textScale: Float? = null
            var prefer: AccessibilityPreferences? = null
            var safeArea: SnapshotInsetsDp? = null
            var keyboardInsetDp: Float? = null
            var chrome = false
            var atSeconds: Double? = null
            var atSpec: String? = null
            var settle = false
            var fps = 60.0
            var frames: Int? = null
            var startSeconds = 0.0
            var startSpec: String? = null
            var every = 1
            var maxDurationSeconds: Double? = null
            var outDir: String? = null
            var stripPath: String? = null
            var cols = 6
            val crops = ArrayList<CropSpec>()
            var treePath: String? = null
            val treeAtSeconds = ArrayList<Double>()
            val treeAtSpecs = ArrayList<String>()
            var a11yAuditPath: String? = null
            var scriptPath: String? = null
            var manifestPath: String? = null
            var diffBaselineDir: String? = null
            var diffOutDir: String? = null
            var diffThresholdPercent = 0.0
            var listScenes = false
            var listDevices = false
            var json = false
            var inspectSocket: String? = null
            val params = LinkedHashMap<String, String>()
            var help = false
            val extraArgs = ArrayList<String>()

            var i = 0
            while (i < args.size) {
                val token = args[i]
                if (token == "--") {
                    for (j in i + 1 until args.size) extraArgs.add(args[j])
                    break
                }
                val eqIdx = if (token.startsWith("--")) token.indexOf('=') else -1
                val flag = if (eqIdx >= 0) token.substring(0, eqIdx) else token
                val inlineValue = if (eqIdx >= 0) token.substring(eqIdx + 1) else null

                fun requireValue(): String {
                    if (inlineValue != null) return inlineValue
                    if (i + 1 >= args.size) {
                        throw IllegalArgumentException("Flag $flag requires a value")
                    }
                    i++
                    return args[i]
                }

                fun rejectInlineValue() {
                    if (inlineValue != null) {
                        throw IllegalArgumentException("Flag $flag does not take a value")
                    }
                }

                when (flag) {
                    "--snap" -> snap = requireNonBlankPath(flag, requireValue())
                    "--plan" -> plan = requireNonBlankPath(flag, requireValue())
                    "--scene", "--screen", "--story" -> {
                        val v = requireValue().trim()
                        if (v.isEmpty()) throw IllegalArgumentException("$flag must not be empty")
                        scene = v
                    }
                    "--variant" -> {
                        val v = requireValue().trim()
                        if (v.isEmpty()) throw IllegalArgumentException("$flag must not be empty")
                        variant = v
                    }
                    "--device" -> {
                        val v = requireValue().trim()
                        if (v.isEmpty()) throw IllegalArgumentException("$flag must not be empty")
                        device = v
                    }
                    "--size" -> sizeDp = parseSizeDp(requireValue())
                    "--scale" -> scale = parseFloatInRange(flag, requireValue(), 0.01f, 16f)
                    "--theme" -> {
                        val v = requireValue().trim()
                        if (v.isEmpty()) throw IllegalArgumentException("$flag must not be empty")
                        theme = v
                    }
                    "--rtl" -> {
                        rejectInlineValue()
                        sawRtl = true
                        layoutDirection = LayoutDirection.Rtl
                    }
                    "--ltr" -> {
                        rejectInlineValue()
                        sawLtr = true
                        layoutDirection = LayoutDirection.Ltr
                    }
                    "--locale" -> {
                        val v = requireValue().trim()
                        if (v.isEmpty()) throw IllegalArgumentException("$flag must not be empty")
                        locale = v
                    }
                    "--text-scale" -> textScale = parseFloatInRange(flag, requireValue(), MIN_TEXT_SCALE, MAX_TEXT_SCALE)
                    "--prefer" -> {
                        val (parsed, sawNone) = parsePreferWithReset(requireValue())
                        prefer = mergePreferences(prefer, parsed, sawNone)
                    }
                    "--safe-area" -> safeArea = parseSafeArea(requireValue())
                    "--keyboard-inset" -> keyboardInsetDp = parseFloatInRange(flag, requireValue(), 0f, 4096f)
                    "--chrome" -> {
                        rejectInlineValue()
                        chrome = true
                    }
                    "--at" -> {
                        val raw = requireValue()
                        when (val parsed = SnapshotTimeSpec.parse(raw, flag)) {
                            is SnapshotTimeSpec.Seconds -> {
                                atSeconds = parsed.value
                                atSpec = null
                            }
                            is SnapshotTimeSpec.MarkOffset -> {
                                atSeconds = null
                                atSpec = raw.trim()
                            }
                        }
                    }
                    "--settle" -> {
                        rejectInlineValue()
                        settle = true
                    }
                    "--fps" -> {
                        val v = parseDoubleInRange(flag, requireValue(), 0.0, MAX_FPS)
                        if (v <= 0.0) throw IllegalArgumentException("--fps must be greater than 0")
                        fps = v
                    }
                    "--frames" -> frames = parseIntInRange(flag, requireValue(), 0, 1_000_000)
                    "--start" -> {
                        val raw = requireValue()
                        when (val parsed = SnapshotTimeSpec.parse(raw, flag)) {
                            is SnapshotTimeSpec.Seconds -> {
                                startSeconds = parsed.value
                                startSpec = null
                            }
                            is SnapshotTimeSpec.MarkOffset -> {
                                startSeconds = 0.0
                                startSpec = raw.trim()
                            }
                        }
                    }
                    "--every" -> every = parseIntInRange(flag, requireValue(), 1, 100_000)
                    "--max-duration" -> maxDurationSeconds = parseDoubleInRange(flag, requireValue(), 0.0, MAX_SECONDS)
                    "--out" -> outDir = requireNonBlankPath(flag, requireValue())
                    "--strip" -> stripPath = requireNonBlankPath(flag, requireValue())
                    "--cols" -> cols = parseIntInRange(flag, requireValue(), 1, 1024)
                    "--crop" -> crops.add(parseCrop(requireValue()))
                    "--tree" -> treePath = requireNonBlankPath(flag, requireValue())
                    "--tree-at" -> {
                        val raw = requireValue()
                        val rawParts = raw.split(',')
                        val parts = ArrayList<String>(rawParts.size)
                        for (part in rawParts) {
                            val trimmed = part.trim()
                            if (trimmed.isEmpty()) {
                                throw IllegalArgumentException("--tree-at must not contain empty entries in '$raw'")
                            }
                            parts.add(trimmed)
                        }
                        if (parts.isEmpty()) {
                            throw IllegalArgumentException("--tree-at must contain at least one timestamp or mark")
                        }
                        for (part in parts) {
                            when (val parsed = SnapshotTimeSpec.parse(part, flag)) {
                                is SnapshotTimeSpec.Seconds -> {
                                    treeAtSeconds.add(parsed.value)
                                    treeAtSpecs.add(part)
                                }
                                is SnapshotTimeSpec.MarkOffset -> {
                                    treeAtSpecs.add(part)
                                }
                            }
                        }
                    }
                    "--a11y-audit" -> a11yAuditPath = requireNonBlankPath(flag, requireValue())
                    "--script" -> scriptPath = requireNonBlankPath(flag, requireValue())
                    "--manifest" -> manifestPath = requireNonBlankPath(flag, requireValue())
                    "--diff-baseline" -> diffBaselineDir = requireNonBlankPath(flag, requireValue())
                    "--diff-out" -> diffOutDir = requireNonBlankPath(flag, requireValue())
                    "--diff-threshold" -> diffThresholdPercent = parseDoubleInRange(flag, requireValue(), 0.0, 100.0)
                    "--list-scenes", "--list-stories", "--list-screens" -> {
                        rejectInlineValue()
                        listScenes = true
                    }
                    "--list-devices" -> {
                        rejectInlineValue()
                        listDevices = true
                    }
                    "--json" -> {
                        rejectInlineValue()
                        json = true
                    }
                    "--inspect-socket" -> inspectSocket = requireNonBlankPath(flag, requireValue())
                    "--param" -> {
                        val entry = requireValue()
                        val sep = entry.indexOf('=')
                        if (sep <= 0) {
                            throw IllegalArgumentException("--param expects KEY=VALUE, got '$entry'")
                        }
                        val k = entry.substring(0, sep).trim()
                        if (k.isEmpty()) {
                            throw IllegalArgumentException("--param key must not be empty")
                        }
                        params[k] = entry.substring(sep + 1)
                    }
                    "--help", "-h" -> {
                        rejectInlineValue()
                        help = true
                    }
                    else -> extraArgs.add(token)
                }
                i++
            }

            if (sawRtl && sawLtr) {
                throw IllegalArgumentException("--rtl and --ltr are mutually exclusive")
            }
            if (plan != null && scriptPath != null) {
                throw IllegalArgumentException("--plan and --script are mutually exclusive")
            }

            return SnapshotArgs(
                snap = snap,
                plan = plan,
                scene = scene,
                variant = variant,
                device = device,
                sizeDp = sizeDp,
                scale = scale,
                theme = theme,
                layoutDirection = layoutDirection,
                locale = locale,
                textScale = textScale,
                prefer = prefer,
                safeArea = safeArea,
                keyboardInsetDp = keyboardInsetDp,
                chrome = chrome,
                atSeconds = atSeconds,
                settle = settle,
                fps = fps,
                frames = frames,
                startSeconds = startSeconds,
                every = every,
                maxDurationSeconds = maxDurationSeconds,
                outDir = outDir,
                stripPath = stripPath,
                cols = cols,
                crops = crops,
                treePath = treePath,
                treeAtSeconds = treeAtSeconds,
                a11yAuditPath = a11yAuditPath,
                scriptPath = scriptPath,
                manifestPath = manifestPath,
                diffBaselineDir = diffBaselineDir,
                diffOutDir = diffOutDir,
                diffThresholdPercent = diffThresholdPercent,
                listScenes = listScenes,
                listDevices = listDevices,
                json = json,
                inspectSocket = inspectSocket,
                params = params,
                help = help,
                extraArgs = extraArgs,
                atSpec = atSpec,
                startSpec = startSpec,
                treeAtSpecs = treeAtSpecs,
            )
        }

        /** Generates formatted CLI help text directly from [FLAGS]. */
        fun helpText(): String {
            val sb = StringBuilder()
            sb.appendLine("Compose Multiplatform Snapshot & Headless Capture")
            sb.appendLine()
            sb.appendLine("Options:")
            val labels = FLAGS.map { spec ->
                buildString {
                    if (spec.short != null) {
                        append(spec.short).append(", ")
                    }
                    append(spec.name)
                    when (val v = spec.value) {
                        FlagValue.None -> Unit
                        is FlagValue.Required -> append(' ').append(v.placeholder)
                        is FlagValue.Optional -> append(" [").append(v.placeholder).append(']')
                    }
                }
            }
            val width = (labels.maxOfOrNull { it.length } ?: 20) + 2
            for (i in FLAGS.indices) {
                val spec = FLAGS[i]
                sb.append("  ")
                sb.append(labels[i].padEnd(width))
                sb.append(spec.description)
                if (spec.repeatable) sb.append(" (repeatable)")
                sb.appendLine()
            }
            return sb.toString()
        }

        /** Parses `"WxH"` (case-insensitive `x` or `×`) into finite positive dp dimensions. */
        fun parseSizeDp(raw: String): Pair<Float, Float> {
            val trimmed = raw.trim()
            val sep = trimmed.indexOfAny(charArrayOf('x', 'X', '×'))
            if (sep <= 0 || sep >= trimmed.length - 1 ||
                trimmed.indexOfAny(charArrayOf('x', 'X', '×'), sep + 1) >= 0
            ) {
                throw IllegalArgumentException("--size must be formatted as WxH (e.g. 1280x840), got '$raw'")
            }
            val w = trimmed.substring(0, sep).trim().toFloatOrNull()
                ?: throw IllegalArgumentException("--size width must be a number, got '$raw'")
            val h = trimmed.substring(sep + 1).trim().toFloatOrNull()
                ?: throw IllegalArgumentException("--size height must be a number, got '$raw'")
            if (!w.isFinite() || !h.isFinite() || w < 1f || h < 1f || w > 16_384f || h > 16_384f) {
                throw IllegalArgumentException("--size dimensions must be finite values in [1, 16384], got '$raw'")
            }
            return w to h
        }

        /**
         * Parses comma-separated accessibility preferences:
         * `reduce-motion`, `reduce-transparency`, `increase-contrast` (underscores allowed), or `none`.
         */
        fun parsePrefer(raw: String): AccessibilityPreferences = parsePreferWithReset(raw).first

        private fun parsePreferWithReset(raw: String): Pair<AccessibilityPreferences, Boolean> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                throw IllegalArgumentException(
                    "--prefer must not be empty; expected reduce-motion, reduce-transparency, increase-contrast, or none"
                )
            }
            var reduceMotion = false
            var reduceTransparency = false
            var increaseContrast = false
            var sawNone = false
            for (part in trimmed.split(',')) {
                val token = part.trim().lowercase().replace('_', '-')
                if (token.isEmpty()) {
                    throw IllegalArgumentException(
                        "--prefer must not contain empty entries in '$raw'"
                    )
                }
                when (token) {
                    "none" -> {
                        sawNone = true
                        reduceMotion = false
                        reduceTransparency = false
                        increaseContrast = false
                    }
                    "reduce-motion", "reduced-motion" -> reduceMotion = true
                    "reduce-transparency", "reduced-transparency" -> reduceTransparency = true
                    "increase-contrast", "increased-contrast" -> increaseContrast = true
                    else -> throw IllegalArgumentException(
                        "Unknown preference '$part'; expected reduce-motion, reduce-transparency, increase-contrast, or none"
                    )
                }
            }
            return AccessibilityPreferences(
                reduceMotion = reduceMotion,
                reduceTransparency = reduceTransparency,
                increaseContrast = increaseContrast,
            ) to sawNone
        }

        /**
         * Parses safe-area insets in dp: `"T,R,B,L"` (or uniform `"N"`, or `"vertical,horizontal"`).
         */
        fun parseSafeArea(raw: String): SnapshotInsetsDp {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                throw IllegalArgumentException("--safe-area must be T,R,B,L in dp (or uniform N)")
            }
            val parts = trimmed.split(',').map { it.trim() }
            val values = parts.map { part ->
                val v = part.toFloatOrNull()
                    ?: throw IllegalArgumentException("--safe-area values must be finite numbers >= 0, got '$raw'")
                if (!v.isFinite() || v < 0f || v > 4096f) {
                    throw IllegalArgumentException("--safe-area values must be finite numbers in [0, 4096], got '$raw'")
                }
                v
            }
            return when (values.size) {
                1 -> SnapshotInsetsDp(values[0], values[0], values[0], values[0])
                2 -> SnapshotInsetsDp(values[0], values[1], values[0], values[1])
                4 -> SnapshotInsetsDp(values[0], values[1], values[2], values[3])
                else -> throw IllegalArgumentException(
                    "--safe-area expects 1, 2, or 4 values (T,R,B,L), got ${values.size} in '$raw'"
                )
            }
        }

        /**
         * Parses a crop specification: either a semantics key/path (optionally prefixed with
         * `"key:"` to disambiguate numeric comma-separated keys) or `"x,y,w,h"` in dp.
         */
        fun parseCrop(raw: String): CropSpec {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                throw IllegalArgumentException("--crop must be a key/path or x,y,w,h in dp")
            }
            if (trimmed.startsWith("key:", ignoreCase = true)) {
                val explicitKey = trimmed.substring(4).trim()
                if (explicitKey.isEmpty()) {
                    throw IllegalArgumentException("--crop 'key:' prefix requires a non-empty semantics key")
                }
                return CropSpec.ByKey(explicitKey)
            }
            if (!trimmed.contains(',')) {
                return CropSpec.ByKey(trimmed)
            }
            val parts = trimmed.split(',').map { it.trim() }
            if (parts.size != 4) {
                return CropSpec.ByKey(trimmed)
            }
            val parsedNums = parts.map { it.toFloatOrNull() }
            if (parsedNums.any { it == null }) {
                return CropSpec.ByKey(trimmed)
            }
            val vals = parsedNums.map { v ->
                if (!v!!.isFinite()) {
                    throw IllegalArgumentException("--crop rectangle values must be finite numbers, got '$raw'")
                }
                v
            }
            if (vals[0] < 0f || vals[1] < 0f || vals[2] <= 0f || vals[3] <= 0f) {
                throw IllegalArgumentException(
                    "--crop rectangle requires x >= 0, y >= 0, width > 0, height > 0, got '$raw'"
                )
            }
            if (vals[0] > 16_384f || vals[1] > 16_384f || vals[2] > 16_384f || vals[3] > 16_384f) {
                throw IllegalArgumentException(
                    "--crop rectangle bounds must be <= 16384 dp, got '$raw'"
                )
            }
            return CropSpec.ByRectDp(vals[0], vals[1], vals[2], vals[3])
        }

        private fun requireNonBlankPath(flag: String, value: String): String {
            if (value.isBlank() || value.indexOf('\u0000') >= 0) {
                throw IllegalArgumentException("$flag must be a non-empty path without NUL bytes")
            }
            return value
        }

        private fun parseFloatInRange(flag: String, raw: String, min: Float, max: Float): Float {
            val v = raw.trim().toFloatOrNull()
                ?: throw IllegalArgumentException("$flag must be a number, got '$raw'")
            if (!v.isFinite() || v < min || v > max) {
                throw IllegalArgumentException("$flag must be a finite number in [$min, $max], got '$raw'")
            }
            return v
        }

        private fun parseDoubleInRange(flag: String, raw: String, min: Double, max: Double): Double {
            val v = raw.trim().toDoubleOrNull()
                ?: throw IllegalArgumentException("$flag must be a finite number, got '$raw'")
            if (!v.isFinite() || v < min || v > max) {
                throw IllegalArgumentException("$flag must be a finite number in [$min, $max], got '$raw'")
            }
            return v
        }

        private fun parseIntInRange(flag: String, raw: String, min: Int, max: Int): Int {
            val v = raw.trim().toIntOrNull()
                ?: throw IllegalArgumentException("$flag must be an integer, got '$raw'")
            if (v < min || v > max) {
                throw IllegalArgumentException("$flag must be an integer in [$min, $max], got '$raw'")
            }
            return v
        }

        private fun mergePreferences(
            base: AccessibilityPreferences?,
            patch: AccessibilityPreferences,
            reset: Boolean,
        ): AccessibilityPreferences {
            if (base == null || reset) return patch
            return AccessibilityPreferences(
                reduceMotion = base.reduceMotion || patch.reduceMotion,
                reduceTransparency = base.reduceTransparency || patch.reduceTransparency,
                increaseContrast = base.increaseContrast || patch.increaseContrast,
            )
        }
    }
}
