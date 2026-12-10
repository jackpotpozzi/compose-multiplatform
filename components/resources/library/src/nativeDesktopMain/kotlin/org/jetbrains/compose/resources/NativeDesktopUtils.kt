package org.jetbrains.compose.resources

internal const val NATIVE_DESKTOP_RESOURCES_DIR_ENV = "COMPOSE_RESOURCES_DIR"
internal const val NATIVE_DESKTOP_RESOURCES_SUBDIR = "compose-resources"

internal data class ParsedLocale(
    val language: String,
    val script: String,
    val region: String
)

/**
 * Parses a BCP-47 (Windows, e.g. `en-US`, `zh-Hans-CN`, `sr-Cyrl-RS`) or POSIX
 * (Linux, e.g. `en_US.UTF-8`, `sr_RS@latin`, `zh_CN.utf8`, `fr_FR:en_US`, `C`, `POSIX`)
 * locale tag into language, script, and region qualifiers.
 */
internal fun parseBcp47OrPosixLocale(raw: String?): ParsedLocale {
    val cleaned = raw?.trim().orEmpty()
    if (cleaned.isEmpty()) {
        return ParsedLocale("en", "", "")
    }

    // Handle colon-separated LANGUAGE lists (e.g. "fr_FR:en_US:en")
    val candidates = cleaned.split(':').map { it.trim() }.filter { it.isNotEmpty() }
    val selected = candidates.firstOrNull { !isPosixDefaultLocale(it) }
        ?: candidates.firstOrNull()
        ?: return ParsedLocale("en", "", "")

    if (isPosixDefaultLocale(selected)) {
        return ParsedLocale("en", "", "")
    }

    val modifier = selected.substringAfter('@', "")
    val withoutModifier = selected.substringBefore('@')
    val withoutEncoding = withoutModifier.substringBefore('.')

    val parts = withoutEncoding.split('-', '_').filter { it.isNotEmpty() }
    if (parts.isEmpty()) {
        return ParsedLocale("en", "", "")
    }

    val language = parts[0].lowercase()
    var script = ""
    var region = ""

    for (i in 1 until parts.size) {
        val part = parts[i]
        when {
            script.isEmpty() && part.length == 4 && part.all { it.isLetter() } -> {
                script = part.lowercase().replaceFirstChar { it.uppercaseChar() }
            }
            region.isEmpty() && (
                (part.length == 2 && part.all { it.isLetter() }) ||
                    (part.length == 3 && part.all { it.isDigit() })
                ) -> {
                region = part.uppercase()
            }
        }
    }

    if (script.isEmpty() && modifier.isNotEmpty()) {
        script = when (modifier.lowercase()) {
            "latin" -> "Latn"
            "cyrillic" -> "Cyrl"
            else -> ""
        }
    }

    return ParsedLocale(
        language = language.ifEmpty { "en" },
        script = script,
        region = region
    )
}

private fun isPosixDefaultLocale(tag: String): Boolean {
    val base = tag.substringBefore('.').substringBefore('@')
    return base.equals("C", ignoreCase = true) || base.equals("POSIX", ignoreCase = true)
}

internal fun normalizeRelativeResourcePath(path: String): String =
    path.replace('\\', '/').trimStart('/')

internal fun buildWindowsSearchPaths(
    envDir: String?,
    exeDir: String?,
    cwd: String?,
    relativePath: String
): List<String> {
    val rel = normalizeRelativeResourcePath(relativePath).replace('/', '\\')
    val result = mutableListOf<String>()

    fun addCandidate(base: String?, vararg segments: String) {
        val trimmed = base?.trim()?.trimEnd('\\', '/') ?: return
        if (trimmed.isEmpty()) return
        val joined = buildString {
            append(trimmed)
            for (seg in segments) {
                val cleanSeg = seg.trim('\\', '/')
                if (cleanSeg.isNotEmpty()) {
                    append('\\')
                    append(cleanSeg)
                }
            }
        }
        if (joined !in result) {
            result.add(joined)
        }
    }

    // 1. COMPOSE_RESOURCES_DIR
    addCandidate(envDir, rel)
    // 2. <exeDir>\compose-resources\<path>
    addCandidate(exeDir, NATIVE_DESKTOP_RESOURCES_SUBDIR, rel)
    // 3. <cwd>\compose-resources\<path>
    addCandidate(cwd, NATIVE_DESKTOP_RESOURCES_SUBDIR, rel)

    return result
}

internal fun buildLinuxSearchPaths(
    envDir: String?,
    exeDir: String?,
    appName: String?,
    cwd: String?,
    relativePath: String
): List<String> {
    val rel = normalizeRelativeResourcePath(relativePath)
    val result = mutableListOf<String>()

    fun addCandidate(base: String?, vararg segments: String) {
        val trimmed = base?.trim()?.let { if (it == "/") "/" else it.trimEnd('/') } ?: return
        if (trimmed.isEmpty()) return
        val joined = buildString {
            append(trimmed)
            for (seg in segments) {
                val cleanSeg = seg.trim('/')
                if (cleanSeg.isNotEmpty()) {
                    if (!endsWith('/')) append('/')
                    append(cleanSeg)
                }
            }
        }
        if (joined !in result) {
            result.add(joined)
        }
    }

    // 1. COMPOSE_RESOURCES_DIR
    addCandidate(envDir, rel)
    // 2. <exeDir>/compose-resources/<path>
    addCandidate(exeDir, NATIVE_DESKTOP_RESOURCES_SUBDIR, rel)
    // 3. <exeDir>/../share/<appName>/compose-resources/<path>
    if (!appName.isNullOrBlank()) {
        addCandidate(exeDir, "..", "share", appName, NATIVE_DESKTOP_RESOURCES_SUBDIR, rel)
    }
    // 4. <cwd>/compose-resources/<path>
    addCandidate(cwd, NATIVE_DESKTOP_RESOURCES_SUBDIR, rel)

    return result
}

internal fun windowsPathToFileUri(windowsPath: String): String {
    var path = windowsPath.replace('\\', '/')
    if (path.startsWith("//?/UNC/", ignoreCase = true)) {
        path = "//" + path.substring(8)
    } else if (path.startsWith("//?/")) {
        path = path.substring(4)
    }

    val encoded = encodeUriPath(path)
    return when {
        encoded.startsWith("//") -> "file:$encoded"
        encoded.startsWith("/") -> "file://$encoded"
        else -> "file:///$encoded"
    }
}

internal fun linuxPathToFileUri(linuxPath: String): String {
    val encoded = encodeUriPath(linuxPath)
    return if (encoded.startsWith("/")) {
        "file://$encoded"
    } else {
        "file:///$encoded"
    }
}

internal fun encodeUriPath(path: String): String {
    val bytes = path.encodeToByteArray()
    val sb = StringBuilder(bytes.size)
    for (b in bytes) {
        val ch = b.toInt() and 0xFF
        val isUnreservedOrPathSep =
            (ch in 'A'.code..'Z'.code) ||
                (ch in 'a'.code..'z'.code) ||
                (ch in '0'.code..'9'.code) ||
                ch == '-'.code || ch == '.'.code || ch == '_'.code || ch == '~'.code ||
                ch == '/'.code || ch == ':'.code
        if (isUnreservedOrPathSep) {
            sb.append(ch.toChar())
        } else {
            sb.append('%')
            sb.append(HEX_DIGITS[ch ushr 4])
            sb.append(HEX_DIGITS[ch and 0x0F])
        }
    }
    return sb.toString()
}

internal fun resolveLinuxScaleFactor(gdkScale: String?, qtScale: String?): Float {
    val gdk = gdkScale?.trim()?.toFloatOrNull()?.takeIf { it > 0f }
    if (gdk != null) return gdk
    val qt = qtScale?.trim()?.toFloatOrNull()?.takeIf { it > 0f }
    if (qt != null) return qt
    return 1.0f
}

private val HEX_DIGITS = charArrayOf(
    '0', '1', '2', '3', '4', '5', '6', '7',
    '8', '9', 'A', 'B', 'C', 'D', 'E', 'F'
)
