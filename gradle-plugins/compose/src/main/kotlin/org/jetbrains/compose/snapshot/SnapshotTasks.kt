/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.snapshot

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.compose.internal.utils.ioFileOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject

internal const val SNAPSHOT_PROP_PREFIX = "compose.snapshot."
internal const val SNAPSHOT_PROP_SCREEN = "compose.snapshot.screen"
internal const val SNAPSHOT_PROP_DEVICE = "compose.snapshot.device"
internal const val SNAPSHOT_PROP_THEME = "compose.snapshot.theme"
internal const val SNAPSHOT_PROP_PLAN = "compose.snapshot.plan"
internal const val SNAPSHOT_PROP_OUT = "compose.snapshot.out"
internal const val SNAPSHOT_PROP_CHROME = "compose.snapshot.chrome"
internal const val SNAPSHOT_PROP_TREE = "compose.snapshot.tree"
internal const val SNAPSHOT_PROP_CROP = "compose.snapshot.crop"
internal const val SNAPSHOT_PROP_SCRIPT = "compose.snapshot.script"
internal const val SNAPSHOT_PROP_STRIP = "compose.snapshot.strip"

/**
 * Shared configuration-cache-safe specification used to build CLI arguments
 * and Android system properties for snapshot capture tasks.
 */
internal data class SnapshotInvocationSpec(
    val outputDir: File,
    val manifestFile: File?,
    val configuredPlanFile: File?,
    val generatedPlanFile: File?,
    val devices: List<String>,
    val themes: List<String>,
    val chrome: Boolean,
    val settle: Boolean,
    val emitTrees: Boolean,
    val emitA11yAudit: Boolean,
    val diffBaselineDir: File?,
    val diffOutDir: File?,
    val diffThresholdPercent: Double,
    val extraArgs: List<String>,
    val overrideScreen: String? = null,
    val overrideDevice: String? = null,
    val overrideTheme: String? = null,
    val overridePlan: String? = null,
    val overrideOut: String? = null,
    val overrideChrome: String? = null,
    val overrideTree: String? = null,
    val overrideCrop: String? = null,
    val overrideScript: String? = null,
    val overrideStrip: String? = null,
)

internal fun escapeJsonString(value: String): String {
    val sb = StringBuilder(value.length + 8)
    for (ch in value) {
        when (ch) {
            '\\' -> sb.append("\\\\")
            '"' -> sb.append("\\\"")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (ch.code < 0x20) {
                sb.append("\\u")
                sb.append(ch.code.toString(16).padStart(4, '0'))
            } else {
                sb.append(ch)
            }
        }
    }
    return sb.toString()
}

private fun jsonStringLiteral(value: String): String = "\"${escapeJsonString(value)}\""

private fun normalizedPath(file: File): String = file.path.replace('\\', '/')

internal fun sanitizeSnapshotSlugSegment(raw: String): String {
    val cleaned = raw.trim().lowercase().replace(Regex("[^a-z0-9._-]+"), "-")
        .trim('-', '_')
    return cleaned.ifEmpty { "item" }
}

private fun normalizeList(values: List<String>, fallback: List<String> = emptyList()): List<String> {
    val normalized = values.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    return normalized.ifEmpty { fallback }
}

private fun parseBooleanOverride(raw: String?): Boolean? = when (raw?.trim()?.lowercase()) {
    "true", "1", "yes" -> true
    "false", "0", "no" -> false
    else -> null
}

private fun resolveArtifactPath(raw: String, baseDir: File, defaultName: String): String {
    val trimmed = raw.trim()
    return if (trimmed.equals("true", ignoreCase = true)) {
        normalizedPath(baseDir.resolve(defaultName))
    } else {
        trimmed
    }
}

private fun validateDiffThresholdPercent(diffThresholdPercent: Double) {
    if (!diffThresholdPercent.isFinite() || diffThresholdPercent < 0.0) {
        throw GradleException(
            "Invalid diffThresholdPercent ($diffThresholdPercent): expected a finite value >= 0.0."
        )
    }
}

internal fun resolvePlanOutputDir(rawOverrideOut: String?, defaultOutputDir: File): File {
    val trimmed = rawOverrideOut?.trim()?.takeIf { it.isNotEmpty() } ?: return defaultOutputDir
    if (trimmed.endsWith(".png", ignoreCase = true)) {
        throw GradleException(
            "Property '$SNAPSHOT_PROP_OUT' cannot be a .png file path ('$trimmed') in multi-shot plan mode. " +
                "Pass a directory path or specify '$SNAPSHOT_PROP_SCREEN' for a single-shot capture."
        )
    }
    return File(trimmed)
}

private fun appendDiffCliArgs(
    args: MutableList<String>,
    diffBaselineDir: File?,
    diffOutDir: File?,
    diffThresholdPercent: Double,
) {
    validateDiffThresholdPercent(diffThresholdPercent)
    if (diffBaselineDir != null) {
        args.add("--diff-baseline")
        args.add(diffBaselineDir.path)
        if (diffOutDir != null) {
            args.add("--diff-out")
            args.add(diffOutDir.path)
        }
        if (diffThresholdPercent > 0.0) {
            args.add("--diff-threshold")
            args.add(diffThresholdPercent.toString())
        }
    } else if (diffOutDir != null) {
        args.add("--diff-out")
        args.add(diffOutDir.path)
    }
}

/**
 * Generates a JSON `--plan` file compatible with `SnapshotPlanParser` (`{"defaults": ..., "shots": [...]}`).
 * Emits `screens × devices × themes` entries with absolute forward-slash artifact paths.
 */
internal fun buildSnapshotPlanJson(
    screens: List<String>,
    devices: List<String>,
    themes: List<String>,
    outputDir: File,
    chrome: Boolean,
    settle: Boolean,
    emitTrees: Boolean,
    emitA11yAudit: Boolean,
    diffBaselineDir: File? = null,
    diffOutDir: File? = null,
    diffThresholdPercent: Double = 0.0,
): String {
    validateDiffThresholdPercent(diffThresholdPercent)
    val normalizedScreens = normalizeList(screens)
    val normalizedDevices = normalizeList(devices, fallback = listOf("desktop"))
    val normalizedThemes = normalizeList(themes, fallback = listOf("dark"))

    val sb = StringBuilder(512)
    sb.append("{\n")
    sb.append("  \"defaults\": {\n")
    sb.append("    \"chrome\": ").append(chrome).append(",\n")
    sb.append("    \"settle\": ").append(settle)
    if (diffBaselineDir != null) {
        sb.append(",\n    \"diffBaseline\": ").append(jsonStringLiteral(normalizedPath(diffBaselineDir)))
    }
    if (diffOutDir != null) {
        sb.append(",\n    \"diffOut\": ").append(jsonStringLiteral(normalizedPath(diffOutDir)))
    }
    if (diffThresholdPercent > 0.0) {
        sb.append(",\n    \"diffThreshold\": ").append(diffThresholdPercent)
    }
    sb.append("\n  },\n")
    sb.append("  \"shots\": [\n")

    val total = normalizedScreens.size * normalizedDevices.size * normalizedThemes.size
    var index = 0
    for (screen in normalizedScreens) {
        for (device in normalizedDevices) {
            for (theme in normalizedThemes) {
                val slug = listOf(
                    sanitizeSnapshotSlugSegment(screen),
                    sanitizeSnapshotSlugSegment(device),
                    sanitizeSnapshotSlugSegment(theme),
                ).joinToString("__")
                val outPath = normalizedPath(outputDir.resolve("$slug.png"))

                sb.append("    {\n")
                sb.append("      \"scene\": ").append(jsonStringLiteral(screen)).append(",\n")
                sb.append("      \"device\": ").append(jsonStringLiteral(device)).append(",\n")
                sb.append("      \"theme\": ").append(jsonStringLiteral(theme)).append(",\n")
                sb.append("      \"out\": ").append(jsonStringLiteral(outPath))
                if (emitTrees) {
                    val treePath = normalizedPath(outputDir.resolve("$slug.tree.json"))
                    sb.append(",\n      \"tree\": ").append(jsonStringLiteral(treePath))
                }
                if (emitA11yAudit) {
                    val auditPath = normalizedPath(outputDir.resolve("$slug.a11y.json"))
                    sb.append(",\n      \"a11yAudit\": ").append(jsonStringLiteral(auditPath))
                }
                sb.append("\n    }")
                index++
                if (index < total) {
                    sb.append(",")
                }
                sb.append("\n")
            }
        }
    }

    sb.append("  ]\n")
    sb.append("}\n")
    return sb.toString()
}

/**
 * Extracts screen identifiers (`fullPath`, falling back to `id`) from the top-level `"screens"`
 * array of `--list-scenes --json` output without requiring an external JSON dependency.
 */
internal fun extractScreenIdsFromListScenesJson(jsonText: String): List<String> =
    try {
        ListScenesJsonReader(jsonText).readScreenIds()
    } catch (_: JsonParseException) {
        emptyList()
    }

private class JsonParseException : RuntimeException()

private class ListScenesJsonReader(private val input: String) {
    private var pos = 0

    fun readScreenIds(): List<String> {
        skipWhitespace()
        if (pos >= input.length || input[pos] != '{') {
            return emptyList()
        }
        pos++
        skipWhitespace()
        if (pos < input.length && input[pos] == '}') {
            pos++
            return emptyList()
        }

        val screens = mutableListOf<String>()
        while (true) {
            val key = readString()
            skipWhitespace()
            expect(':')
            skipWhitespace()
            if (key == "screens" && pos < input.length && input[pos] == '[') {
                screens.clear()
                readScreensArray(screens)
            } else {
                skipValue(depth = 0)
            }
            skipWhitespace()
            if (pos >= input.length) throw JsonParseException()
            when (input[pos]) {
                ',' -> {
                    pos++
                    skipWhitespace()
                }
                '}' -> {
                    pos++
                    return screens.distinct()
                }
                else -> throw JsonParseException()
            }
        }
    }

    private fun readScreensArray(out: MutableList<String>) {
        expect('[')
        skipWhitespace()
        if (pos < input.length && input[pos] == ']') {
            pos++
            return
        }
        while (true) {
            skipWhitespace()
            if (pos < input.length && input[pos] == '{') {
                readScreenObject()?.let { out.add(it) }
            } else {
                skipValue(depth = 0)
            }
            skipWhitespace()
            if (pos >= input.length) throw JsonParseException()
            when (input[pos]) {
                ',' -> {
                    pos++
                    skipWhitespace()
                }
                ']' -> {
                    pos++
                    return
                }
                else -> throw JsonParseException()
            }
        }
    }

    private fun readScreenObject(): String? {
        expect('{')
        skipWhitespace()
        if (pos < input.length && input[pos] == '}') {
            pos++
            return null
        }
        var fullPath: String? = null
        var id: String? = null
        while (true) {
            val key = readString()
            skipWhitespace()
            expect(':')
            skipWhitespace()
            when (key) {
                "fullPath" -> {
                    if (pos < input.length && input[pos] == '"') {
                        fullPath = readString()
                    } else {
                        fullPath = null
                        skipValue(depth = 0)
                    }
                }
                "id" -> {
                    if (pos < input.length && input[pos] == '"') {
                        id = readString()
                    } else {
                        id = null
                        skipValue(depth = 0)
                    }
                }
                else -> skipValue(depth = 0)
            }
            skipWhitespace()
            if (pos >= input.length) throw JsonParseException()
            when (input[pos]) {
                ',' -> {
                    pos++
                    skipWhitespace()
                }
                '}' -> {
                    pos++
                    return fullPath?.takeIf { it.isNotBlank() } ?: id?.takeIf { it.isNotBlank() }
                }
                else -> throw JsonParseException()
            }
        }
    }

    private fun skipValue(depth: Int) {
        if (depth > MAX_JSON_DEPTH) throw JsonParseException()
        skipWhitespace()
        if (pos >= input.length) throw JsonParseException()
        when (input[pos]) {
            '{' -> {
                pos++
                skipWhitespace()
                if (pos < input.length && input[pos] == '}') {
                    pos++
                    return
                }
                while (true) {
                    readString()
                    skipWhitespace()
                    expect(':')
                    skipValue(depth + 1)
                    skipWhitespace()
                    if (pos >= input.length) throw JsonParseException()
                    when (input[pos]) {
                        ',' -> {
                            pos++
                            skipWhitespace()
                        }
                        '}' -> {
                            pos++
                            return
                        }
                        else -> throw JsonParseException()
                    }
                }
            }
            '[' -> {
                pos++
                skipWhitespace()
                if (pos < input.length && input[pos] == ']') {
                    pos++
                    return
                }
                while (true) {
                    skipValue(depth + 1)
                    skipWhitespace()
                    if (pos >= input.length) throw JsonParseException()
                    when (input[pos]) {
                        ',' -> {
                            pos++
                            skipWhitespace()
                        }
                        ']' -> {
                            pos++
                            return
                        }
                        else -> throw JsonParseException()
                    }
                }
            }
            '"' -> readString()
            't' -> expectLiteral("true")
            'f' -> expectLiteral("false")
            'n' -> expectLiteral("null")
            '-', in '0'..'9' -> skipNumber()
            else -> throw JsonParseException()
        }
    }

    private fun readString(): String {
        skipWhitespace()
        expect('"')
        val sb = StringBuilder()
        while (pos < input.length) {
            val ch = input[pos++]
            when (ch) {
                '"' -> return sb.toString()
                '\\' -> {
                    if (pos >= input.length) throw JsonParseException()
                    when (input[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > input.length) throw JsonParseException()
                            val hex = input.substring(pos, pos + 4)
                            val code = hex.toIntOrNull(16) ?: throw JsonParseException()
                            sb.append(code.toChar())
                            pos += 4
                        }
                        else -> throw JsonParseException()
                    }
                }
                else -> {
                    if (ch.code < 0x20) throw JsonParseException()
                    sb.append(ch)
                }
            }
        }
        throw JsonParseException()
    }

    private fun skipNumber() {
        if (pos < input.length && input[pos] == '-') pos++
        if (pos >= input.length) throw JsonParseException()
        if (input[pos] == '0') {
            pos++
        } else if (input[pos] in '1'..'9') {
            while (pos < input.length && input[pos] in '0'..'9') pos++
        } else {
            throw JsonParseException()
        }
        if (pos < input.length && input[pos] == '.') {
            pos++
            if (pos >= input.length || input[pos] !in '0'..'9') throw JsonParseException()
            while (pos < input.length && input[pos] in '0'..'9') pos++
        }
        if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
            pos++
            if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
            if (pos >= input.length || input[pos] !in '0'..'9') throw JsonParseException()
            while (pos < input.length && input[pos] in '0'..'9') pos++
        }
    }

    private fun expectLiteral(literal: String) {
        if (!input.startsWith(literal, startIndex = pos)) throw JsonParseException()
        pos += literal.length
    }

    private fun expect(expected: Char) {
        if (pos >= input.length || input[pos] != expected) throw JsonParseException()
        pos++
    }

    private fun skipWhitespace() {
        while (pos < input.length) {
            when (input[pos]) {
                ' ', '\t', '\r', '\n' -> pos++
                else -> return
            }
        }
    }

    private companion object {
        const val MAX_JSON_DEPTH = 128
    }
}

/**
 * Builds CLI arguments for either a native snapshot executable or a JVM snapshot runner.
 */
internal fun buildSnapshotCliArgs(spec: SnapshotInvocationSpec): List<String> {
    val args = mutableListOf<String>()

    val overridePlan = spec.overridePlan?.trim()?.takeIf { it.isNotEmpty() }
    val overrideScript = spec.overrideScript?.trim()?.takeIf { it.isNotEmpty() }
    val overrideScreen = spec.overrideScreen?.trim()?.takeIf { it.isNotEmpty() }
    val overrideDevice = spec.overrideDevice?.trim()?.takeIf { it.isNotEmpty() }
    val overrideTheme = spec.overrideTheme?.trim()?.takeIf { it.isNotEmpty() }
    val overrideOut = spec.overrideOut?.trim()?.takeIf { it.isNotEmpty() }
    val overrideCrop = spec.overrideCrop?.trim()?.takeIf { it.isNotEmpty() }
    val overrideStrip = spec.overrideStrip?.trim()?.takeIf { it.isNotEmpty() }
    val overrideTree = spec.overrideTree?.trim()?.takeIf { it.isNotEmpty() }
    val effectiveChrome = parseBooleanOverride(spec.overrideChrome) ?: spec.chrome

    val isSingleShotOverride = overrideScreen != null ||
        overrideDevice != null ||
        overrideTheme != null ||
        overrideCrop != null ||
        overrideStrip != null

    val effectiveOutDir = when {
        overrideOut == null -> spec.outputDir
        overrideOut.endsWith(".png", ignoreCase = true) -> File(overrideOut).parentFile ?: spec.outputDir
        else -> File(overrideOut)
    }

    when {
        overridePlan != null -> {
            args.add("--plan")
            args.add(overridePlan)
            args.add("--out")
            args.add(overrideOut ?: spec.outputDir.path)
            if (spec.manifestFile != null) {
                args.add("--manifest")
                args.add(spec.manifestFile.path)
            }
            if (effectiveChrome) args.add("--chrome")
            if (spec.settle) args.add("--settle")
            if (overrideTree != null && parseBooleanOverride(overrideTree) != false) {
                args.add("--tree")
                args.add(resolveArtifactPath(overrideTree, effectiveOutDir, "tree.json"))
            }
            if (overrideCrop != null) {
                args.add("--crop")
                args.add(overrideCrop)
            }
            if (overrideStrip != null && parseBooleanOverride(overrideStrip) != false) {
                args.add("--strip")
                args.add(resolveArtifactPath(overrideStrip, effectiveOutDir, "strip.png"))
            }
        }

        overrideScript != null -> {
            args.add("--script")
            args.add(overrideScript)
            if (overrideScreen != null) {
                args.add("--scene")
                args.add(overrideScreen)
            }
            if (overrideDevice != null) {
                args.add("--device")
                args.add(overrideDevice)
            }
            if (overrideTheme != null) {
                args.add("--theme")
                args.add(overrideTheme)
            }
            args.add("--out")
            args.add(overrideOut ?: spec.outputDir.path)
            if (spec.manifestFile != null) {
                args.add("--manifest")
                args.add(spec.manifestFile.path)
            }
            if (effectiveChrome) args.add("--chrome")
            if (spec.settle) args.add("--settle")
            if (overrideTree != null && parseBooleanOverride(overrideTree) != false) {
                args.add("--tree")
                args.add(resolveArtifactPath(overrideTree, effectiveOutDir, "script.tree.json"))
            } else if (overrideTree == null && spec.emitTrees) {
                args.add("--tree")
                args.add(effectiveOutDir.resolve("script.tree.json").path)
            }
            if (spec.emitA11yAudit) {
                args.add("--a11y-audit")
                args.add(effectiveOutDir.resolve("script.a11y.json").path)
            }
            if (overrideCrop != null) {
                args.add("--crop")
                args.add(overrideCrop)
            }
            if (overrideStrip != null && parseBooleanOverride(overrideStrip) != false) {
                args.add("--strip")
                args.add(resolveArtifactPath(overrideStrip, effectiveOutDir, "script.strip.png"))
            }
        }

        isSingleShotOverride -> {
            val shotDevice = overrideDevice ?: spec.devices.firstOrNull { it.isNotBlank() }?.trim()
            val shotTheme = overrideTheme ?: spec.themes.firstOrNull { it.isNotBlank() }?.trim()
            val slug = listOfNotNull(overrideScreen, shotDevice, shotTheme)
                .joinToString("__") { sanitizeSnapshotSlugSegment(it) }
                .ifEmpty { "snapshot" }

            if (overrideScreen != null) {
                args.add("--scene")
                args.add(overrideScreen)
            }
            if (shotDevice != null) {
                args.add("--device")
                args.add(shotDevice)
            }
            if (shotTheme != null) {
                args.add("--theme")
                args.add(shotTheme)
            }

            if (overrideStrip != null && parseBooleanOverride(overrideStrip) != false) {
                args.add("--out")
                args.add(overrideOut ?: effectiveOutDir.path)
                args.add("--strip")
                args.add(resolveArtifactPath(overrideStrip, effectiveOutDir, "$slug.strip.png"))
            } else if (overrideOut != null && overrideOut.endsWith(".png", ignoreCase = true)) {
                args.add("--snap")
                args.add(overrideOut)
            } else {
                args.add("--snap")
                args.add(effectiveOutDir.resolve("$slug.png").path)
            }

            if (spec.manifestFile != null) {
                args.add("--manifest")
                args.add(spec.manifestFile.path)
            }
            if (effectiveChrome) args.add("--chrome")
            if (spec.settle) args.add("--settle")

            if (overrideTree != null && parseBooleanOverride(overrideTree) != false) {
                args.add("--tree")
                args.add(resolveArtifactPath(overrideTree, effectiveOutDir, "$slug.tree.json"))
            } else if (overrideTree == null && spec.emitTrees) {
                args.add("--tree")
                args.add(effectiveOutDir.resolve("$slug.tree.json").path)
            }
            if (spec.emitA11yAudit) {
                args.add("--a11y-audit")
                args.add(effectiveOutDir.resolve("$slug.a11y.json").path)
            }
            if (overrideCrop != null) {
                args.add("--crop")
                args.add(overrideCrop)
            }
        }

        else -> {
            val planFile = spec.configuredPlanFile ?: spec.generatedPlanFile
            if (planFile != null) {
                args.add("--plan")
                args.add(planFile.path)
            }
            args.add("--out")
            args.add(overrideOut ?: spec.outputDir.path)
            if (spec.manifestFile != null) {
                args.add("--manifest")
                args.add(spec.manifestFile.path)
            }
            if (effectiveChrome) args.add("--chrome")
            if (spec.settle) args.add("--settle")
            if (overrideTree != null && parseBooleanOverride(overrideTree) != false) {
                args.add("--tree")
                args.add(resolveArtifactPath(overrideTree, effectiveOutDir, "tree.json"))
            }
        }
    }

    appendDiffCliArgs(
        args = args,
        diffBaselineDir = spec.diffBaselineDir,
        diffOutDir = spec.diffOutDir,
        diffThresholdPercent = spec.diffThresholdPercent,
    )
    args.addAll(spec.extraArgs)
    return args
}

/**
 * Builds `-Dcompose.snapshot.*` JVM system properties for Android Robolectric host tests.
 */
internal fun buildAndroidSnapshotSystemProperties(
    spec: SnapshotInvocationSpec,
    hasExplicitScreens: Boolean = true,
): Map<String, String> {
    val props = linkedMapOf<String, String>()

    val overridePlan = spec.overridePlan?.trim()?.takeIf { it.isNotEmpty() }
    val overrideScript = spec.overrideScript?.trim()?.takeIf { it.isNotEmpty() }
    val overrideScreen = spec.overrideScreen?.trim()?.takeIf { it.isNotEmpty() }
    val overrideDevice = spec.overrideDevice?.trim()?.takeIf { it.isNotEmpty() }
    val overrideTheme = spec.overrideTheme?.trim()?.takeIf { it.isNotEmpty() }
    val overrideOut = spec.overrideOut?.trim()?.takeIf { it.isNotEmpty() }
    val overrideCrop = spec.overrideCrop?.trim()?.takeIf { it.isNotEmpty() }
    val overrideStrip = spec.overrideStrip?.trim()?.takeIf { it.isNotEmpty() }
    val overrideTree = spec.overrideTree?.trim()?.takeIf { it.isNotEmpty() }
    val effectiveChrome = parseBooleanOverride(spec.overrideChrome) ?: spec.chrome

    val isSingleShotOverride = overrideScreen != null ||
        overrideDevice != null ||
        overrideTheme != null ||
        overrideCrop != null ||
        overrideStrip != null

    val effectivePlan = overridePlan
        ?: if (!isSingleShotOverride && overrideScript == null) {
            spec.configuredPlanFile?.path
                ?: spec.generatedPlanFile?.takeIf { hasExplicitScreens }?.path
        } else {
            null
        }

    if (effectivePlan != null) {
        props[SNAPSHOT_PROP_PLAN] = effectivePlan
    }
    props[SNAPSHOT_PROP_OUT] = overrideOut ?: spec.outputDir.path
    if (overrideScreen != null) {
        props[SNAPSHOT_PROP_SCREEN] = overrideScreen
    }
    if (overrideDevice != null) {
        props[SNAPSHOT_PROP_DEVICE] = overrideDevice
    }
    if (overrideTheme != null) {
        props[SNAPSHOT_PROP_THEME] = overrideTheme
    }
    props[SNAPSHOT_PROP_CHROME] = effectiveChrome.toString()
    props["compose.snapshot.settle"] = spec.settle.toString()

    if (overrideTree != null) {
        props[SNAPSHOT_PROP_TREE] = overrideTree
    } else if (spec.emitTrees) {
        props[SNAPSHOT_PROP_TREE] = "true"
    }
    if (spec.emitA11yAudit) {
        props["compose.snapshot.a11yAudit"] = "true"
    }
    if (overrideCrop != null) {
        props[SNAPSHOT_PROP_CROP] = overrideCrop
    }
    if (overrideScript != null) {
        props[SNAPSHOT_PROP_SCRIPT] = overrideScript
    }
    if (overrideStrip != null) {
        props[SNAPSHOT_PROP_STRIP] = overrideStrip
    }
    if (spec.manifestFile != null) {
        props["compose.snapshot.manifest"] = spec.manifestFile.path
    }
    if (spec.diffBaselineDir != null) {
        props["compose.snapshot.diffBaseline"] = spec.diffBaselineDir.path
    }
    if (spec.diffOutDir != null) {
        props["compose.snapshot.diffOut"] = spec.diffOutDir.path
    }
    validateDiffThresholdPercent(spec.diffThresholdPercent)
    if (spec.diffThresholdPercent > 0.0) {
        props["compose.snapshot.diffThreshold"] = spec.diffThresholdPercent.toString()
    }
    return props
}

/**
 * Configuration-cache-safe base class holding common snapshot settings and CLI property overrides.
 */
@DisableCachingByDefault(because = "Executes headless UI snapshot capture")
abstract class AbstractSnapshotCaptureTask : DefaultTask() {
    @get:Input
    abstract val snapshotEnabled: Property<Boolean>

    @get:Internal
    abstract val outputDir: DirectoryProperty

    @get:Internal
    abstract val manifestFile: RegularFileProperty

    @get:Internal
    abstract val configuredPlanFile: RegularFileProperty

    @get:Internal
    abstract val generatedPlanFile: RegularFileProperty

    @get:Internal
    abstract val autoPlanFile: RegularFileProperty

    @get:Input
    abstract val screens: ListProperty<String>

    @get:Input
    abstract val devices: ListProperty<String>

    @get:Input
    abstract val themes: ListProperty<String>

    @get:Input
    abstract val chrome: Property<Boolean>

    @get:Input
    abstract val settle: Property<Boolean>

    @get:Input
    abstract val emitTrees: Property<Boolean>

    @get:Input
    abstract val emitA11yAudit: Property<Boolean>

    @get:Internal
    abstract val diffBaselineDir: DirectoryProperty

    @get:Internal
    abstract val diffOutDir: DirectoryProperty

    @get:Input
    abstract val diffThresholdPercent: Property<Double>

    @get:Input
    abstract val extraArgs: ListProperty<String>

    @get:Input
    @get:Optional
    abstract val overrideScreen: Property<String>

    @get:Input
    @get:Optional
    abstract val overrideDevice: Property<String>

    @get:Input
    @get:Optional
    abstract val overrideTheme: Property<String>

    @get:Input
    @get:Optional
    abstract val overridePlan: Property<String>

    @get:Input
    @get:Optional
    abstract val overrideOut: Property<String>

    @get:Input
    @get:Optional
    abstract val overrideChrome: Property<String>

    @get:Input
    @get:Optional
    abstract val overrideTree: Property<String>

    @get:Input
    @get:Optional
    abstract val overrideCrop: Property<String>

    @get:Input
    @get:Optional
    abstract val overrideScript: Property<String>

    @get:Input
    @get:Optional
    abstract val overrideStrip: Property<String>

    init {
        onlyIf { (it as AbstractSnapshotCaptureTask).snapshotEnabled.getOrElse(true) }
        outputs.upToDateWhen { false }
    }

    internal fun toInvocationSpec(): SnapshotInvocationSpec = SnapshotInvocationSpec(
        outputDir = outputDir.get().asFile,
        manifestFile = manifestFile.ioFileOrNull,
        configuredPlanFile = configuredPlanFile.ioFileOrNull,
        generatedPlanFile = generatedPlanFile.ioFileOrNull,
        devices = devices.orNull.orEmpty(),
        themes = themes.orNull.orEmpty(),
        chrome = chrome.getOrElse(false),
        settle = settle.getOrElse(true),
        emitTrees = emitTrees.getOrElse(false),
        emitA11yAudit = emitA11yAudit.getOrElse(false),
        diffBaselineDir = diffBaselineDir.ioFileOrNull,
        diffOutDir = diffOutDir.ioFileOrNull,
        diffThresholdPercent = diffThresholdPercent.getOrElse(0.0),
        extraArgs = extraArgs.orNull.orEmpty(),
        overrideScreen = overrideScreen.orNull,
        overrideDevice = overrideDevice.orNull,
        overrideTheme = overrideTheme.orNull,
        overridePlan = overridePlan.orNull,
        overrideOut = overrideOut.orNull,
        overrideChrome = overrideChrome.orNull,
        overrideTree = overrideTree.orNull,
        overrideCrop = overrideCrop.orNull,
        overrideScript = overrideScript.orNull,
        overrideStrip = overrideStrip.orNull,
    )

    internal fun needsAutoDiscoveredPlan(spec: SnapshotInvocationSpec): Boolean {
        val hasOverridePlan = !spec.overridePlan.isNullOrBlank()
        val hasOverrideScript = !spec.overrideScript.isNullOrBlank()
        val hasSingleShot = !spec.overrideScreen.isNullOrBlank() ||
            !spec.overrideDevice.isNullOrBlank() ||
            !spec.overrideTheme.isNullOrBlank() ||
            !spec.overrideCrop.isNullOrBlank() ||
            !spec.overrideStrip.isNullOrBlank()
        return !hasOverridePlan &&
            !hasOverrideScript &&
            !hasSingleShot &&
            spec.configuredPlanFile == null &&
            normalizeList(screens.orNull.orEmpty()).isEmpty()
    }

    internal fun writeAutoDiscoveredPlan(
        spec: SnapshotInvocationSpec,
        discoveredScreens: List<String>,
    ): File {
        if (discoveredScreens.isEmpty()) {
            throw GradleException("Snapshot catalog reported no screens from --list-scenes --json.")
        }
        val effectiveOutDir = resolvePlanOutputDir(spec.overrideOut, spec.outputDir)
        val effectiveChrome = parseBooleanOverride(spec.overrideChrome) ?: spec.chrome
        val json = buildSnapshotPlanJson(
            screens = discoveredScreens,
            devices = spec.devices,
            themes = spec.themes,
            outputDir = effectiveOutDir,
            chrome = effectiveChrome,
            settle = spec.settle,
            emitTrees = spec.emitTrees,
            emitA11yAudit = spec.emitA11yAudit,
            diffBaselineDir = spec.diffBaselineDir,
            diffOutDir = spec.diffOutDir,
            diffThresholdPercent = spec.diffThresholdPercent,
        )
        val targetPlan = autoPlanFile.ioFileOrNull
            ?: spec.outputDir.resolve("$name-auto-plan.json")
        targetPlan.parentFile?.mkdirs()
        targetPlan.writeText(json, Charsets.UTF_8)
        return targetPlan
    }

    internal fun ensureOutputDirectories(spec: SnapshotInvocationSpec) {
        spec.outputDir.mkdirs()
        spec.manifestFile?.parentFile?.mkdirs()
        spec.diffOutDir?.mkdirs()
        spec.overrideOut?.trim()?.takeIf { it.isNotEmpty() }?.let { rawOut ->
            val target = File(rawOut)
            if (rawOut.endsWith(".png", ignoreCase = true)) {
                target.absoluteFile.parentFile?.mkdirs()
            } else {
                target.mkdirs()
            }
        }
    }
}

/**
 * Generates a `--plan` JSON file from `screens × devices × themes` when no explicit
 * `compose.snapshots.planFile` is supplied.
 */
@DisableCachingByDefault(because = "Small generated snapshot plan manifest")
abstract class GenerateSnapshotPlanTask : DefaultTask() {
    @get:Input
    abstract val screens: ListProperty<String>

    @get:Input
    abstract val devices: ListProperty<String>

    @get:Input
    abstract val themes: ListProperty<String>

    @get:Input
    abstract val outputDirPath: Property<String>

    @get:Input
    @get:Optional
    abstract val overrideOut: Property<String>

    @get:Input
    abstract val chrome: Property<Boolean>

    @get:Input
    abstract val settle: Property<Boolean>

    @get:Input
    abstract val emitTrees: Property<Boolean>

    @get:Input
    abstract val emitA11yAudit: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val diffBaselineDirPath: Property<String>

    @get:Input
    @get:Optional
    abstract val diffOutDirPath: Property<String>

    @get:Input
    abstract val diffThresholdPercent: Property<Double>

    @get:Input
    abstract val skipGeneration: Property<Boolean>

    @get:OutputFile
    abstract val planOutputFile: RegularFileProperty

    init {
        onlyIf { !(it as GenerateSnapshotPlanTask).skipGeneration.getOrElse(false) }
    }

    @TaskAction
    fun generatePlan() {
        val targetFile = planOutputFile.get().asFile
        val effectiveOutDir = resolvePlanOutputDir(overrideOut.orNull, File(outputDirPath.get()))
        val json = buildSnapshotPlanJson(
            screens = screens.orNull.orEmpty(),
            devices = devices.orNull.orEmpty(),
            themes = themes.orNull.orEmpty(),
            outputDir = effectiveOutDir,
            chrome = chrome.getOrElse(false),
            settle = settle.getOrElse(true),
            emitTrees = emitTrees.getOrElse(false),
            emitA11yAudit = emitA11yAudit.getOrElse(false),
            diffBaselineDir = diffBaselineDirPath.orNull?.takeIf { it.isNotBlank() }?.let(::File),
            diffOutDir = diffOutDirPath.orNull?.takeIf { it.isNotBlank() }?.let(::File),
            diffThresholdPercent = diffThresholdPercent.getOrElse(0.0),
        )
        targetFile.parentFile?.mkdirs()
        targetFile.writeText(json, Charsets.UTF_8)
    }
}

/**
 * Invokes the native Compose executable (`mingwX64` / `linuxX64`) headlessly to capture snapshots.
 */
@DisableCachingByDefault(because = "Invokes headless native Compose executable")
abstract class ComposeCaptureNativeSnapshotsTask : AbstractSnapshotCaptureTask() {
    @get:Inject
    protected abstract val execOperations: ExecOperations

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val executable: RegularFileProperty

    @TaskAction
    fun captureNative() {
        val exeFile = executable.ioFileOrNull
            ?: throw GradleException(
                "No native executable configured for composeCaptureNativeSnapshots. " +
                    "Set compose.snapshots.nativeExecutable or configure a host mingwX64/linuxX64 debugExecutable target."
            )
        if (!exeFile.isFile) {
            throw GradleException("Native snapshot executable does not exist: ${exeFile.absolutePath}")
        }

        val rawSpec = toInvocationSpec()
        ensureOutputDirectories(rawSpec)
        val spec = if (needsAutoDiscoveredPlan(rawSpec)) {
            val stdout = ByteArrayOutputStream()
            execOperations.exec { execSpec ->
                execSpec.workingDir = exeFile.absoluteFile.parentFile
                execSpec.executable = exeFile.absolutePath
                execSpec.args("--list-scenes", "--json")
                execSpec.standardOutput = stdout
            }.assertNormalExitValue()
            val discovered = extractScreenIdsFromListScenesJson(stdout.toString(Charsets.UTF_8.name()))
            val planFile = writeAutoDiscoveredPlan(rawSpec, discovered)
            rawSpec.copy(generatedPlanFile = planFile)
        } else {
            rawSpec
        }
        val cliArgs = buildSnapshotCliArgs(spec)
        logger.lifecycle("Capturing native Compose snapshots with {} {}", exeFile.name, cliArgs.joinToString(" "))

        execOperations.exec { execSpec ->
            execSpec.workingDir = exeFile.absoluteFile.parentFile
            execSpec.executable = exeFile.absolutePath
            execSpec.args(cliArgs)
        }.assertNormalExitValue()
    }
}

/**
 * Invokes the configured JVM runner (`desktopMainClass`) headlessly to capture desktop snapshots.
 */
@DisableCachingByDefault(because = "Invokes headless JVM Compose snapshot runner")
abstract class ComposeCaptureDesktopSnapshotsTask : AbstractSnapshotCaptureTask() {
    @get:Inject
    protected abstract val execOperations: ExecOperations

    @get:Input
    @get:Optional
    abstract val mainClass: Property<String>

    @get:Classpath
    abstract val runtimeClasspath: ConfigurableFileCollection

    @TaskAction
    fun captureDesktop() {
        val entryMainClass = mainClass.orNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw GradleException(
                "compose.snapshots.desktopMainClass must be set to run composeCaptureDesktopScreenshots."
            )
        if (runtimeClasspath.isEmpty) {
            throw GradleException(
                "No JVM runtime classpath found for composeCaptureDesktopScreenshots. " +
                    "Ensure a Kotlin JVM or KMP jvm() target is configured."
            )
        }

        val rawSpec = toInvocationSpec()
        ensureOutputDirectories(rawSpec)
        val spec = if (needsAutoDiscoveredPlan(rawSpec)) {
            val stdout = ByteArrayOutputStream()
            execOperations.javaexec { javaSpec ->
                javaSpec.mainClass.set(entryMainClass)
                javaSpec.classpath(runtimeClasspath)
                javaSpec.args("--list-scenes", "--json")
                javaSpec.standardOutput = stdout
            }.assertNormalExitValue()
            val discovered = extractScreenIdsFromListScenesJson(stdout.toString(Charsets.UTF_8.name()))
            val planFile = writeAutoDiscoveredPlan(rawSpec, discovered)
            rawSpec.copy(generatedPlanFile = planFile)
        } else {
            rawSpec
        }
        val cliArgs = buildSnapshotCliArgs(spec)
        logger.lifecycle("Capturing desktop JVM Compose snapshots via {} {}", entryMainClass, cliArgs.joinToString(" "))

        execOperations.javaexec { javaSpec ->
            javaSpec.mainClass.set(entryMainClass)
            javaSpec.classpath(runtimeClasspath)
            javaSpec.args(cliArgs)
        }.assertNormalExitValue()
    }
}

/**
 * Coordinates Android Robolectric host snapshot capture by depending on `testAndroidHostTest`
 * or `testDebugUnitTest` configured with lazy `-Dcompose.snapshot.*` system properties.
 */
@DisableCachingByDefault(because = "Delegates snapshot capture to Android Robolectric host test task")
abstract class ComposeCaptureAndroidSnapshotsTask : AbstractSnapshotCaptureTask() {
    @get:Input
    @get:Optional
    abstract val androidTestTaskName: Property<String>

    @get:Input
    @get:Optional
    abstract val androidTestFilter: Property<String>

    @TaskAction
    fun captureAndroid() {
        val testTask = androidTestTaskName.orNull?.takeIf { it.isNotBlank() }
            ?: throw GradleException(
                "No Android host test task (testAndroidHostTest or testDebugUnitTest) found for composeCaptureAndroidScreenshots."
            )
        val spec = toInvocationSpec()
        ensureOutputDirectories(spec)
        val hasExplicitScreens = normalizeList(screens.orNull.orEmpty()).isNotEmpty()
        val sysProps = buildAndroidSnapshotSystemProperties(spec, hasExplicitScreens = hasExplicitScreens)
        logger.lifecycle(
            "Android Compose snapshots completed via {} ({})",
            testTask,
            sysProps.entries.joinToString(", ") { "${it.key}=${it.value}" },
        )
    }
}

/**
 * Lists registered scenes in the snapshot catalog using `--list-scenes --json`.
 */
@DisableCachingByDefault(because = "Queries snapshot catalog scenes from executable or JVM runner")
abstract class ComposeListScreensTask : DefaultTask() {
    @get:Inject
    protected abstract val execOperations: ExecOperations

    @get:Input
    abstract val snapshotEnabled: Property<Boolean>

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val nativeExecutable: RegularFileProperty

    @get:Input
    @get:Optional
    abstract val desktopMainClass: Property<String>

    @get:Classpath
    abstract val desktopRuntimeClasspath: ConfigurableFileCollection

    @get:Input
    abstract val preferDesktopRunner: Property<Boolean>

    init {
        onlyIf { (it as ComposeListScreensTask).snapshotEnabled.getOrElse(true) }
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun listScreens() {
        val mainClassName = desktopMainClass.orNull?.trim()?.takeIf { it.isNotEmpty() }
        val nativeExe = nativeExecutable.ioFileOrNull?.takeIf { it.isFile }
        val preferDesktop = preferDesktopRunner.getOrElse(false) || nativeExe == null

        when {
            mainClassName != null && !desktopRuntimeClasspath.isEmpty && preferDesktop -> {
                execOperations.javaexec { javaSpec ->
                    javaSpec.mainClass.set(mainClassName)
                    javaSpec.classpath(desktopRuntimeClasspath)
                    javaSpec.args("--list-scenes", "--json")
                }.assertNormalExitValue()
            }

            nativeExe != null -> {
                execOperations.exec { execSpec ->
                    execSpec.workingDir = nativeExe.absoluteFile.parentFile
                    execSpec.executable = nativeExe.absolutePath
                    execSpec.args("--list-scenes", "--json")
                }.assertNormalExitValue()
            }

            else -> {
                throw GradleException(
                    "No native executable or JVM runner configured for composeListScreens. " +
                        "Set compose.snapshots.nativeExecutable, configure a host mingwX64/linuxX64 debugExecutable, " +
                        "or set compose.snapshots.desktopMainClass."
                )
            }
        }
    }
}

/**
 * Configuration-cache-safe `CommandLineArgumentProvider` supplying `-Dcompose.snapshot.*`
 * system properties to Android Robolectric host test tasks.
 */
internal class SnapshotAndroidJvmArgsProvider(
    @get:Input
    val active: Provider<Boolean>,
    @get:Internal
    val outputDir: Provider<Directory>,
    @get:Internal
    val manifestFile: Provider<RegularFile>,
    @get:Internal
    val configuredPlanFile: Provider<RegularFile>,
    @get:Internal
    val generatedPlanFile: Provider<RegularFile>,
    @get:Input
    val screens: Provider<List<String>>,
    @get:Input
    val devices: Provider<List<String>>,
    @get:Input
    val themes: Provider<List<String>>,
    @get:Input
    val chrome: Provider<Boolean>,
    @get:Input
    val settle: Provider<Boolean>,
    @get:Input
    val emitTrees: Provider<Boolean>,
    @get:Input
    val emitA11yAudit: Provider<Boolean>,
    @get:Internal
    val diffBaselineDir: Provider<Directory>,
    @get:Internal
    val diffOutDir: Provider<Directory>,
    @get:Input
    val diffThresholdPercent: Provider<Double>,
    @get:Input
    @get:Optional
    val overrideScreen: Provider<String>,
    @get:Input
    @get:Optional
    val overrideDevice: Provider<String>,
    @get:Input
    @get:Optional
    val overrideTheme: Provider<String>,
    @get:Input
    @get:Optional
    val overridePlan: Provider<String>,
    @get:Input
    @get:Optional
    val overrideOut: Provider<String>,
    @get:Input
    @get:Optional
    val overrideChrome: Provider<String>,
    @get:Input
    @get:Optional
    val overrideTree: Provider<String>,
    @get:Input
    @get:Optional
    val overrideCrop: Provider<String>,
    @get:Input
    @get:Optional
    val overrideScript: Provider<String>,
    @get:Input
    @get:Optional
    val overrideStrip: Provider<String>,
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> {
        if (!active.getOrElse(false)) return emptyList()
        val spec = SnapshotInvocationSpec(
            outputDir = outputDir.get().asFile,
            manifestFile = manifestFile.ioFileOrNull,
            configuredPlanFile = configuredPlanFile.ioFileOrNull,
            generatedPlanFile = generatedPlanFile.ioFileOrNull,
            devices = devices.orNull.orEmpty(),
            themes = themes.orNull.orEmpty(),
            chrome = chrome.getOrElse(false),
            settle = settle.getOrElse(true),
            emitTrees = emitTrees.getOrElse(false),
            emitA11yAudit = emitA11yAudit.getOrElse(false),
            diffBaselineDir = diffBaselineDir.ioFileOrNull,
            diffOutDir = diffOutDir.ioFileOrNull,
            diffThresholdPercent = diffThresholdPercent.getOrElse(0.0),
            extraArgs = emptyList(),
            overrideScreen = overrideScreen.orNull,
            overrideDevice = overrideDevice.orNull,
            overrideTheme = overrideTheme.orNull,
            overridePlan = overridePlan.orNull,
            overrideOut = overrideOut.orNull,
            overrideChrome = overrideChrome.orNull,
            overrideTree = overrideTree.orNull,
            overrideCrop = overrideCrop.orNull,
            overrideScript = overrideScript.orNull,
            overrideStrip = overrideStrip.orNull,
        )
        val hasExplicitScreens = normalizeList(screens.orNull.orEmpty()).isNotEmpty()
        return buildAndroidSnapshotSystemProperties(spec, hasExplicitScreens = hasExplicitScreens)
            .map { (k, v) -> "-D$k=$v" }
    }
}
