/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.desktop.application.internal.nsis

import org.jetbrains.compose.desktop.application.dsl.FileAssociation
import org.jetbrains.compose.desktop.normalizeUrlSchemes
import org.jetbrains.compose.desktop.nsis.NsisCompression
import org.jetbrains.compose.desktop.nsis.NsisUiStyle
import org.jetbrains.compose.desktop.nsis.WindowsInstallMode
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.max

internal const val UTF8_BOM: Char = '\uFEFF'

internal data class NsisInstallerConfig(
    val appName: String,
    val appVersion: String,
    val executableName: String,
    val stagedAppDir: File,
    val outputInstallerFile: File,
    val vendor: String = "",
    val description: String = "",
    val copyright: String = "",
    val identifier: String = "",
    val upgradeUuid: String = "",
    val installMode: WindowsInstallMode = WindowsInstallMode.PER_USER,
    val installerUi: NsisUiStyle = NsisUiStyle.WIZARD,
    val dirChooser: Boolean = true,
    val desktopShortcut: Boolean = true,
    val startMenuGroup: String = "",
    val autostartOption: Boolean = false,
    val launchAfterInstall: Boolean = true,
    val compression: NsisCompression = NsisCompression.LZMA_SOLID,
    val minWindowsBuild: Int = 19041,
    val languages: List<String> = listOf("English"),
    val urlSchemes: List<String> = emptyList(),
    val fileAssociations: List<FileAssociation> = emptyList(),
    val appDataPaths: List<String> = emptyList(),
    val preInstallExitArg: String = "--exit",
    val preUninstallArg: String = "--uninstall",
    val preUninstallRemoveDataArg: String = "--remove-data",
    val iconFile: File? = null,
    val headerImageFile: File? = null,
    val sidebarImageFile: File? = null,
    val licenseFile: File? = null,
    val customPreInstallNsi: String? = null,
    val customPostInstallNsi: String? = null,
    val customPreUninstallNsi: String? = null
)

internal data class NsisFileManifest(
    val installFilesNsh: String,
    val uninstallFilesNsh: String,
    val fileCount: Int,
    val directoryCount: Int,
    val estimatedSizeKiB: Long
)

internal data class GeneratedNsisProject(
    val scriptDir: File,
    val mainScriptFile: File,
    val installFilesNshFile: File,
    val uninstallFilesNshFile: File,
    val headerBitmapFile: File?,
    val sidebarBitmapFile: File?,
    val manifest: NsisFileManifest
)

internal object NsisScriptGenerator {

    private val DEFAULT_ENGLISH_STRINGS: Map<String, String> = linkedMapOf(
        "Inst_Needs64Bit" to "This application requires a 64-bit version of Windows.",
        "Inst_NeedsWindows" to "This application requires a newer version of Windows.",
        "Inst_Closing" to "Closing running application...",
        "Inst_RemovingOld" to "Removing previous version...",
        "Inst_SecCore" to "Application files (required)",
        "Inst_SecStartMenu" to "Start Menu shortcut",
        "Inst_SecDesktop" to "Desktop shortcut",
        "Inst_SecAutostart" to "Start automatically when Windows starts",
        "Inst_DescCore" to "Core application files and runtime libraries.",
        "Inst_DescStartMenu" to "Add a shortcut to the Windows Start Menu.",
        "Inst_DescDesktop" to "Add a shortcut to the Desktop.",
        "Inst_DescAutostart" to "Launch automatically when you sign in to Windows.",
        "Inst_Run" to "Launch \${APP_NAME}",
        "Inst_RemoveUserData" to "Do you also want to remove saved settings and application data?",
        "Inst_RebootToFinish" to "Some files could not be removed immediately and will be deleted after restarting Windows."
    )

    /**
     * Normalizes an arbitrary application version string (e.g. `"1.2.3"`, `"2.0-rc1"`, `"1.2.3.4"`)
     * into a valid 4-part Windows PE `VIProductVersion` string (`"a.b.c.d"`).
     */
    fun normalizePeVersion(rawVersion: String): String {
        val parts = normalizePeVersionParts(rawVersion)
        return parts.joinToString(".")
    }

    fun normalizePeVersionParts(rawVersion: String): List<Int> {
        val cleaned = rawVersion.trim()
        val numericTokens = Regex("\\d+")
            .findAll(cleaned.substringBefore('-').substringBefore('+'))
            .mapNotNull { it.value.toIntOrNull() }
            .map { it.coerceIn(0, 65535) }
            .take(4)
            .toMutableList()
        if (numericTokens.isEmpty()) {
            return listOf(1, 0, 0, 0)
        }
        while (numericTokens.size < 4) {
            numericTokens.add(0)
        }
        return numericTokens
    }

    /**
     * Normalizes configured MUI2 language names so `"English"` is always first as fallback
     * and duplicates are removed case-insensitively.
     */
    fun normalizeLanguages(languages: List<String>): List<String> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<String>()

        fun addIfNew(lang: String) {
            val trimmed = lang.trim()
            if (trimmed.isEmpty()) return
            if (seen.add(trimmed.lowercase())) {
                result.add(trimmed)
            }
        }

        addIfNew("English")
        languages.forEach(::addIfNew)
        return result
    }

    /**
     * Escapes literal text for inclusion inside an NSIS double-quoted string (`"..."`).
     */
    fun escapeNsisString(raw: String): String = buildString(raw.length + 8) {
        for (ch in raw) {
            when (ch) {
                '$' -> append("$$")
                '"' -> append("\$\\\"")
                '\r' -> append("\$\\r")
                '\n' -> append("\$\\n")
                '\t' -> append("\$\\t")
                else -> append(ch)
            }
        }
    }

    /**
     * Escapes a literal host filesystem path for NSIS directives (`File`, `OutFile`, `MUI_ICON`, etc.).
     */
    fun escapeNsisPath(path: String): String = escapeNsisString(path)

    /**
     * Escapes a path that intentionally contains NSIS variables (e.g. `$LOCALAPPDATA\BeatON`),
     * preserving `$` variable expansion while normalizing separators and escaping quotes.
     */
    fun sanitizeNsisVarPath(raw: String): String =
        raw.trim()
            .replace('/', '\\')
            .replace("\"", "")
            .replace("\r", "")
            .replace("\n", "")

    /**
     * Converts an image (PNG/JPEG/BMP, including alpha-channel images) into a 24-bit RGB Windows BMP
     * compatible with NSIS MUI2 header and welcome/finish sidebar bitmaps.
     */
    fun prepareNsisBitmap(source: File, targetBmp: File): File {
        require(source.isFile) { "NSIS branding image does not exist: ${source.absolutePath}" }
        targetBmp.parentFile?.mkdirs()

        val decoded = ImageIO.read(source)
        if (decoded == null) {
            if (source.extension.equals("bmp", ignoreCase = true)) {
                source.copyTo(targetBmp, overwrite = true)
                return targetBmp
            }
            error("Unable to decode NSIS branding image: ${source.absolutePath}")
        }

        val rgb = BufferedImage(decoded.width, decoded.height, BufferedImage.TYPE_INT_RGB)
        val g = rgb.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, decoded.width, decoded.height)
            g.drawImage(decoded, 0, 0, null)
        } finally {
            g.dispose()
        }

        val written = ImageIO.write(rgb, "bmp", targetBmp)
        check(written && targetBmp.isFile) {
            "Failed to write 24-bit BMP bitmap to ${targetBmp.absolutePath}"
        }
        return targetBmp
    }

    /**
     * Walks [stagedAppDir] deterministically and emits explicit `install-files.nsh` and
     * `uninstall-files.nsh` manifests (replacing WiX `heat.exe`), never emitting `RMDir /r "$INSTDIR"`.
     */
    fun generateFileManifests(stagedAppDir: File): NsisFileManifest {
        require(stagedAppDir.isDirectory) {
            "Staged application directory does not exist: ${stagedAppDir.absolutePath}"
        }

        val filesByRelDir = sortedMapOf<String, MutableList<File>>()
        val allRelDirs = sortedSetOf<String>()
        var totalBytes = 0L
        var fileCount = 0

        stagedAppDir.walkTopDown().forEach { entry ->
            if (entry == stagedAppDir) return@forEach
            val relPath = entry.relativeTo(stagedAppDir).path.replace('/', '\\')
            if (entry.isDirectory) {
                allRelDirs.add(relPath)
            } else if (entry.isFile) {
                val parentRel = entry.parentFile
                    ?.relativeTo(stagedAppDir)
                    ?.path
                    ?.replace('/', '\\')
                    .orEmpty()
                if (parentRel.isNotEmpty()) {
                    allRelDirs.add(parentRel)
                }
                filesByRelDir.getOrPut(parentRel) { mutableListOf() }.add(entry)
                totalBytes += entry.length()
                fileCount++
            }
        }

        val installNsh = buildString {
            append(UTF8_BOM)
            append("; Auto-generated deterministic install file manifest\n")
            for ((relDir, files) in filesByRelDir) {
                val outPath = if (relDir.isEmpty()) {
                    "\$INSTDIR"
                } else {
                    "\$INSTDIR\\${escapeNsisString(relDir)}"
                }
                append("SetOutPath \"").append(outPath).append("\"\n")
                for (file in files.sortedBy { it.name }) {
                    append("File \"").append(escapeNsisPath(file.absolutePath)).append("\"\n")
                }
            }
            // Ensure empty staged subdirectories are created as well
            val emptyDirs = allRelDirs.filter { it !in filesByRelDir }.sorted()
            for (emptyDir in emptyDirs) {
                append("CreateDirectory \"\$INSTDIR\\").append(escapeNsisString(emptyDir)).append("\"\n")
            }
            append("SetOutPath \"\$INSTDIR\"\n")
        }

        val allRelFiles = filesByRelDir.entries.flatMap { (relDir, files) ->
            files.sortedBy { it.name }.map { file ->
                if (relDir.isEmpty()) file.name else "$relDir\\${file.name}"
            }
        }

        // Deepest directories first so non-recursive RMDir cleanly removes empty subtrees.
        val dirsDeepestFirst = allRelDirs.sortedWith(
            compareByDescending<String> { it.count { ch -> ch == '\\' } }
                .thenByDescending { it }
        )

        val uninstallNsh = buildString {
            append(UTF8_BOM)
            append("; Auto-generated deterministic uninstall file manifest (explicit per-file removal)\n")
            for (relFile in allRelFiles) {
                append("Delete /REBOOTOK \"\$INSTDIR\\").append(escapeNsisString(relFile)).append("\"\n")
            }
            for (relDir in dirsDeepestFirst) {
                append("RMDir /REBOOTOK \"\$INSTDIR\\").append(escapeNsisString(relDir)).append("\"\n")
            }
        }

        val estimatedKiB = max(1L, (totalBytes + 1023L) / 1024L)
        return NsisFileManifest(
            installFilesNsh = installNsh,
            uninstallFilesNsh = uninstallNsh,
            fileCount = fileCount,
            directoryCount = allRelDirs.size,
            estimatedSizeKiB = estimatedKiB
        )
    }

    /**
     * Writes `install-files.nsh`, `uninstall-files.nsh`, converted 24-bit branding `.bmp` files,
     * and `installer.nsi` (all UTF-8 with BOM) into [scriptDir].
     */
    fun writeInstallerArtifacts(config: NsisInstallerConfig, scriptDir: File): GeneratedNsisProject {
        scriptDir.mkdirs()

        val manifest = generateFileManifests(config.stagedAppDir)
        val installFilesNshFile = scriptDir.resolve("install-files.nsh")
        val uninstallFilesNshFile = scriptDir.resolve("uninstall-files.nsh")
        installFilesNshFile.writeText(manifest.installFilesNsh, Charsets.UTF_8)
        uninstallFilesNshFile.writeText(manifest.uninstallFilesNsh, Charsets.UTF_8)

        val headerBmp = config.headerImageFile?.takeIf { it.isFile }?.let { src ->
            prepareNsisBitmap(src, scriptDir.resolve("branding-header.bmp"))
        }
        val sidebarBmp = config.sidebarImageFile?.takeIf { it.isFile }?.let { src ->
            prepareNsisBitmap(src, scriptDir.resolve("branding-sidebar.bmp"))
        }

        val resolvedConfig = config.copy(
            headerImageFile = headerBmp,
            sidebarImageFile = sidebarBmp
        )

        val scriptContent = generateInstallerScript(
            config = resolvedConfig,
            manifest = manifest,
            installFilesInclude = installFilesNshFile.name,
            uninstallFilesInclude = uninstallFilesNshFile.name
        )
        val mainScriptFile = scriptDir.resolve("installer.nsi")
        mainScriptFile.writeText(scriptContent, Charsets.UTF_8)

        return GeneratedNsisProject(
            scriptDir = scriptDir,
            mainScriptFile = mainScriptFile,
            installFilesNshFile = installFilesNshFile,
            uninstallFilesNshFile = uninstallFilesNshFile,
            headerBitmapFile = headerBmp,
            sidebarBitmapFile = sidebarBmp,
            manifest = manifest
        )
    }

    /**
     * Generates the full UTF-8 BOM NSIS 3.x script for [config] and [manifest].
     */
    fun generateInstallerScript(
        config: NsisInstallerConfig,
        manifest: NsisFileManifest,
        installFilesInclude: String = "install-files.nsh",
        uninstallFilesInclude: String = "uninstall-files.nsh"
    ): String {
        val appName = config.appName.trim().also {
            require(it.isNotEmpty()) { "appName must not be blank" }
        }
        val appVersion = config.appVersion.trim().ifEmpty { "1.0.0" }
        val peVersion = normalizePeVersion(appVersion)
        val exeName = config.executableName.trim().ifEmpty {
            if (appName.endsWith(".exe", ignoreCase = true)) appName else "$appName.exe"
        }
        val vendor = config.vendor.trim().ifEmpty { appName }
        val description = config.description.trim().ifEmpty { "$appName setup" }
        val copyright = config.copyright.trim()
        val identifier = config.identifier.trim()
        val productKey = config.upgradeUuid.trim()
            .ifEmpty { appName }
            .replace('\\', '_')
            .replace('/', '_')
        val startMenuGroup = config.startMenuGroup.trim().replace('/', '\\').trim('\\')
        val languages = normalizeLanguages(config.languages)
        val schemes = normalizeUrlSchemes(config.urlSchemes)
        val fileAssociations = config.fileAssociations.filter { it.extension.trim().trimStart('.').isNotEmpty() }
        val appDataPaths = config.appDataPaths.map(::sanitizeNsisVarPath).filter { it.isNotEmpty() }
        val exitArg = config.preInstallExitArg.trim()
        val preUninstallArg = config.preUninstallArg.trim()
        val preUninstallRemoveDataArg = config.preUninstallRemoveDataArg.trim()

        val regRoot = when (config.installMode) {
            WindowsInstallMode.PER_USER -> "HKCU"
            WindowsInstallMode.PER_MACHINE -> "HKLM"
            WindowsInstallMode.DUAL -> "SHCTX"
        }
        val shellContext = when (config.installMode) {
            WindowsInstallMode.PER_USER -> "current"
            WindowsInstallMode.PER_MACHINE -> "all"
            WindowsInstallMode.DUAL -> null // Managed by MultiUser.nsh
        }
        val defaultInstDir = when (config.installMode) {
            WindowsInstallMode.PER_USER -> "\$LOCALAPPDATA\\Programs\\\${APP_NAME}"
            WindowsInstallMode.PER_MACHINE -> "\$PROGRAMFILES64\\\${APP_NAME}"
            WindowsInstallMode.DUAL -> "" // Managed by MultiUser.nsh
        }

        val startMenuLinkPath = if (startMenuGroup.isEmpty()) {
            "\$SMPROGRAMS\\\${APP_NAME}.lnk"
        } else {
            "\$SMPROGRAMS\\${escapeNsisString(startMenuGroup)}\\\${APP_NAME}.lnk"
        }
        val startMenuDirPath = if (startMenuGroup.isEmpty()) {
            null
        } else {
            "\$SMPROGRAMS\\${escapeNsisString(startMenuGroup)}"
        }

        val hasOptionalSections = true // SecStartMenu is always available; SecDesktop/SecAutostart optional
        val iconFile = config.iconFile?.takeIf { it.isFile }
        val licenseFile = config.licenseFile?.takeIf { it.isFile }
        val headerBmp = config.headerImageFile?.takeIf { it.isFile }
        val sidebarBmp = config.sidebarImageFile?.takeIf { it.isFile }

        val assocIconFiles = fileAssociations
            .mapNotNull { it.iconFile?.takeIf(File::isFile) }
            .distinctBy { it.absolutePath }
            .mapIndexed { idx, file ->
                val ext = file.extension.ifEmpty { "ico" }
                file.absolutePath to "assoc-icon-$idx.$ext"
            }
            .toMap()

        val progIdBase = (identifier.ifEmpty { appName })
            .replace(Regex("[^A-Za-z0-9._-]"), "")
            .ifEmpty { "ComposeApp" }

        return buildString {
            append(UTF8_BOM)
            append("; Auto-generated by JetBrains Compose Gradle Plugin (NSIS 3.x toolchain)\n")
            append("; CLI options: /S (silent), /D=<dir>, /NS or /NoShortcuts, /R or /Relaunch, /Update (uninstaller)\n\n")

            // 1. Unicode, DPI, OS manifest & compression
            append("Unicode true\n")
            append("ManifestDPIAware true\n")
            append("ManifestSupportedOS all\n")
            when (config.compression) {
                NsisCompression.LZMA_SOLID -> {
                    append("SetCompressor /SOLID lzma\n")
                    append("SetCompressorDictSize 64\n")
                }
                NsisCompression.LZMA -> {
                    append("SetCompressor lzma\n")
                    append("SetCompressorDictSize 64\n")
                }
                NsisCompression.ZLIB -> append("SetCompressor /SOLID zlib\n")
                NsisCompression.BZIP2 -> append("SetCompressor /SOLID bzip2\n")
            }
            append('\n')

            // 2. Constants
            append("!define APP_NAME \"").append(escapeNsisString(appName)).append("\"\n")
            append("!define APP_VERSION \"").append(escapeNsisString(appVersion)).append("\"\n")
            append("!define APP_EXE \"").append(escapeNsisString(exeName)).append("\"\n")
            append("!define PUBLISHER \"").append(escapeNsisString(vendor)).append("\"\n")
            append("!define PRODUCT_KEY \"").append(escapeNsisString(productKey)).append("\"\n")
            append("!define UNINSTALL_ROOT ").append(regRoot).append('\n')
            append("!define UNINSTALL_KEY \"Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\\${PRODUCT_KEY}\"\n")
            append("!define ESTIMATED_SIZE_KB ").append(manifest.estimatedSizeKiB).append('\n')
            if (identifier.isNotEmpty()) {
                append("!define APP_USER_MODEL_ID \"").append(escapeNsisString(identifier)).append("\"\n")
            }
            if (config.minWindowsBuild > 0) {
                append("!define MIN_WINDOWS_BUILD ").append(config.minWindowsBuild).append('\n')
            }
            append("!ifndef OUTPUT\n")
            append("  !define OUTPUT \"").append(escapeNsisPath(config.outputInstallerFile.absolutePath)).append("\"\n")
            append("!endif\n\n")

            // 3. Execution level & MultiUser / standard headers
            when (config.installMode) {
                WindowsInstallMode.PER_USER -> {
                    append("RequestExecutionLevel user\n")
                    append("InstallDir \"").append(defaultInstDir).append("\"\n")
                    append("!define DEFAULT_INSTDIR \"").append(defaultInstDir).append("\"\n")
                }
                WindowsInstallMode.PER_MACHINE -> {
                    append("RequestExecutionLevel admin\n")
                    append("InstallDir \"").append(defaultInstDir).append("\"\n")
                    append("!define DEFAULT_INSTDIR \"").append(defaultInstDir).append("\"\n")
                }
                WindowsInstallMode.DUAL -> {
                    append("!define MULTIUSER_EXECUTIONLEVEL Highest\n")
                    append("!define MULTIUSER_MUI\n")
                    append("!define MULTIUSER_INSTALLMODE_COMMANDLINE\n")
                    append("!define MULTIUSER_USE_PROGRAMFILES64\n")
                    append("!define MULTIUSER_INSTALLMODE_DEFAULT_CURRENTUSER\n")
                    append("!define MULTIUSER_INSTALLMODE_INSTDIR \"\${APP_NAME}\"\n")
                    append("!define MULTIUSER_INSTALLMODE_INSTDIR_REGISTRY_KEY \"\${UNINSTALL_KEY}\"\n")
                    append("!define MULTIUSER_INSTALLMODE_INSTDIR_REGISTRY_VALUENAME \"InstallLocation\"\n")
                    append("!ifdef PREBUILT_UNINSTALLER\n")
                    append("  !define MULTIUSER_NOUNINSTALL\n")
                    append("!endif\n")
                    append("!include \"MultiUser.nsh\"\n")
                }
            }
            append("!include \"MUI2.nsh\"\n")
            append("!include \"x64.nsh\"\n")
            append("!include \"LogicLib.nsh\"\n")
            append("!include \"Sections.nsh\"\n")
            append("!include \"FileFunc.nsh\"\n")
            append("!include \"WordFunc.nsh\"\n\n")

            append("Name \"\${APP_NAME}\"\n")
            append("BrandingText \"\${APP_NAME} \${APP_VERSION}\"\n")
            append("!ifdef EXTRACT_UNINSTALLER_ONLY\n")
            append("  OutFile \"\${UNINSTALLER_EXTRACTOR_OUT}\"\n")
            append("  SetCompress off\n")
            append("  SilentInstall silent\n")
            append("!else\n")
            append("  OutFile \"\${OUTPUT}\"\n")
            if (config.installerUi == NsisUiStyle.ONE_CLICK) {
                append("  AutoCloseWindow true\n")
            }
            append("!endif\n\n")

            // 4. MUI2 Branding & Icon defines
            if (iconFile != null) {
                val escapedIcon = escapeNsisPath(iconFile.absolutePath)
                append("!define MUI_ICON \"").append(escapedIcon).append("\"\n")
                append("!define MUI_UNICON \"").append(escapedIcon).append("\"\n")
            }
            if (headerBmp != null) {
                append("!define MUI_HEADERIMAGE\n")
                append("!define MUI_HEADERIMAGE_BITMAP \"").append(escapeNsisPath(headerBmp.absolutePath)).append("\"\n")
            }
            if (sidebarBmp != null) {
                val escapedSidebar = escapeNsisPath(sidebarBmp.absolutePath)
                append("!define MUI_WELCOMEFINISHPAGE_BITMAP \"").append(escapedSidebar).append("\"\n")
                append("!define MUI_UNWELCOMEFINISHPAGE_BITMAP \"").append(escapedSidebar).append("\"\n")
            }
            append("!define MUI_ABORTWARNING\n")
            append("!define MUI_COMPONENTSPAGE_SMALLDESC\n\n")

            // 5. Pages
            append("!ifndef EXTRACT_UNINSTALLER_ONLY\n")
            when (config.installerUi) {
                NsisUiStyle.WIZARD -> {
                    if (config.launchAfterInstall) {
                        append("  !define MUI_FINISHPAGE_RUN\n")
                        append("  !define MUI_FINISHPAGE_RUN_TEXT \"\$(Inst_Run)\"\n")
                        append("  !define MUI_FINISHPAGE_RUN_FUNCTION LaunchApp\n")
                    }
                    append("  !insertmacro MUI_PAGE_WELCOME\n")
                    if (licenseFile != null) {
                        append("  !insertmacro MUI_PAGE_LICENSE \"").append(escapeNsisPath(licenseFile.absolutePath)).append("\"\n")
                    }
                    if (config.installMode == WindowsInstallMode.DUAL) {
                        append("  !insertmacro MULTIUSER_PAGE_INSTALLMODE\n")
                    }
                    if (hasOptionalSections) {
                        append("  !insertmacro MUI_PAGE_COMPONENTS\n")
                    }
                    if (config.dirChooser) {
                        append("  !insertmacro MUI_PAGE_DIRECTORY\n")
                    }
                    append("  !insertmacro MUI_PAGE_INSTFILES\n")
                    append("  !insertmacro MUI_PAGE_FINISH\n")
                }
                NsisUiStyle.ONE_CLICK -> {
                    append("  !insertmacro MUI_PAGE_INSTFILES\n")
                }
            }
            append("!endif\n\n")

            append("!ifndef PREBUILT_UNINSTALLER\n")
            append("  !insertmacro MUI_UNPAGE_CONFIRM\n")
            append("  !insertmacro MUI_UNPAGE_INSTFILES\n")
            append("!endif\n\n")

            // 6. Languages & LangStrings (English always first)
            for (lang in languages) {
                append("!insertmacro MUI_LANGUAGE \"").append(escapeNsisString(lang)).append("\"\n")
            }
            append('\n')
            for (lang in languages) {
                val langConst = "LANG_${lang.uppercase()}"
                for ((key, text) in DEFAULT_ENGLISH_STRINGS) {
                    append("LangString ").append(key).append(" \${").append(langConst).append("} \"")
                        .append(text).append("\"\n")
                }
            }
            append('\n')

            // 7. PE Version Info
            append("VIProductVersion \"").append(peVersion).append("\"\n")
            append("VIAddVersionKey /LANG=\${LANG_ENGLISH} \"ProductName\" \"\${APP_NAME}\"\n")
            append("VIAddVersionKey /LANG=\${LANG_ENGLISH} \"ProductVersion\" \"\${APP_VERSION}\"\n")
            append("VIAddVersionKey /LANG=\${LANG_ENGLISH} \"FileVersion\" \"\${APP_VERSION}\"\n")
            append("VIAddVersionKey /LANG=\${LANG_ENGLISH} \"CompanyName\" \"\${PUBLISHER}\"\n")
            append("VIAddVersionKey /LANG=\${LANG_ENGLISH} \"FileDescription\" \"")
                .append(escapeNsisString(description)).append("\"\n")
            append("VIAddVersionKey /LANG=\${LANG_ENGLISH} \"LegalCopyright\" \"")
                .append(escapeNsisString(copyright)).append("\"\n")
            append('\n')

            // 8. Helper macros
            append("; Gracefully asks an already-running copy to exit and briefly waits for file lock release.\n")
            append("!macro StopRunningCopy\n")
            append("  \${If} \${FileExists} \"\$INSTDIR\\\${APP_EXE}\"\n")
            append("    DetailPrint \"\$(Inst_Closing)\"\n")
            if (exitArg.isNotEmpty()) {
                append("    ExecWait '\"\$INSTDIR\\\${APP_EXE}\" ").append(escapeNsisString(exitArg)).append("'\n")
            }
            append("    StrCpy \$R5 0\n")
            append("    \${DoWhile} \$R5 < 40\n")
            append("      ClearErrors\n")
            append("      FileOpen \$R6 \"\$INSTDIR\\\${APP_EXE}\" a\n")
            append("      \${IfNot} \${Errors}\n")
            append("        FileClose \$R6\n")
            append("        \${ExitDo}\n")
            append("      \${EndIf}\n")
            append("      Sleep 250\n")
            append("      IntOp \$R5 \$R5 + 1\n")
            append("    \${Loop}\n")
            append("  \${EndIf}\n")
            append("!macroend\n\n")

            if (identifier.isNotEmpty()) {
                append("; Sets System.AppUserModel.ID on a .lnk shortcut via Win32 COM IPropertyStore (no 3rd-party plugin).\n")
                append("!macro SetShortcutAppUserModelId LNK_PATH AUMID\n")
                append("  Push \$0\n")
                append("  Push \$1\n")
                append("  Push \$2\n")
                append("  Push \$3\n")
                append("  Push \$4\n")
                append("  Push \$5\n")
                append("  Push \$6\n")
                append("  StrCpy \$0 \"\${LNK_PATH}\"\n")
                append("  StrCpy \$1 \"\${AUMID}\"\n")
                append("  System::Call 'ole32::CoInitializeEx(p 0, i 2)i.r6'\n")
                append("  System::Call 'shell32::SHGetPropertyStoreFromParsingName(w r0, p 0, i 2, g \"{886D8EEB-8CF2-4446-8D02-CDBA1DBDCF99}\", *p .r2)i.r3'\n")
                append("  \${If} \$3 = 0\n")
                append("  \${AndIf} \$2 != 0\n")
                append("    System::Call '*(g \"{9F4C2855-9F79-4B39-A8D0-E1D42DE1D5F3}\", i 5) p .r4'\n")
                append("    System::Call '*(&w260 r1) p .r3'\n")
                append("    System::Call '*(i 31, i 0, p r3, i 0) p .r5'\n")
                append("    System::Call '\$2->6(p r4, p r5)i'\n")
                append("    System::Call '\$2->7()i'\n")
                append("    System::Call '\$2->2()i'\n")
                append("    System::Free \$5\n")
                append("    System::Free \$3\n")
                append("    System::Free \$4\n")
                append("  \${EndIf}\n")
                append("  \${If} \$6 >= 0\n")
                append("    System::Call 'ole32::CoUninitialize()'\n")
                append("  \${EndIf}\n")
                append("  Pop \$6\n")
                append("  Pop \$5\n")
                append("  Pop \$4\n")
                append("  Pop \$3\n")
                append("  Pop \$2\n")
                append("  Pop \$1\n")
                append("  Pop \$0\n")
                append("!macroend\n\n")
            }

            // 9. Two-pass signing branch vs full installer
            append("!ifdef EXTRACT_UNINSTALLER_ONLY\n")
            append("  Section \"\"\n")
            append("    WriteUninstaller \"\${UNINSTALLER_TARGET}\"\n")
            append("    SetErrorLevel 0\n")
            append("  SectionEnd\n")
            append("!else\n\n")

            // LaunchApp function
            append("Function LaunchApp\n")
            when (config.installMode) {
                WindowsInstallMode.PER_USER -> {
                    append("  Exec '\"\$INSTDIR\\\${APP_EXE}\"'\n")
                }
                WindowsInstallMode.PER_MACHINE -> {
                    // Explorer launches the app de-elevated as the signed-in user.
                    append("  Exec '\"\$WINDIR\\explorer.exe\" \"\$INSTDIR\\\${APP_EXE}\"'\n")
                }
                WindowsInstallMode.DUAL -> {
                    append("  \${If} \$MultiUser.InstallMode == \"AllUsers\"\n")
                    append("    Exec '\"\$WINDIR\\explorer.exe\" \"\$INSTDIR\\\${APP_EXE}\"'\n")
                    append("  \${Else}\n")
                    append("    Exec '\"\$INSTDIR\\\${APP_EXE}\"'\n")
                    append("  \${EndIf}\n")
                }
            }
            append("FunctionEnd\n\n")

            // Hidden upgrade cleanup section (removes obsolete files from previous version without deleting user data)
            append("Section \"-RemovePreviousVersion\"\n")
            append("  SetRegView 64\n")
            append("  ReadRegStr \$0 \${UNINSTALL_ROOT} \"\${UNINSTALL_KEY}\" \"InstallLocation\"\n")
            append("  \${If} \$0 != \"\"\n")
            append("  \${AndIf} \${FileExists} \"\$0\\Uninstall.exe\"\n")
            append("    DetailPrint \"\$(Inst_RemovingOld)\"\n")
            append("    StrCpy \$2 \"\"\n")
            append("    \${If} \$0 == \$INSTDIR\n")
            append("      StrCpy \$2 \"/Update \"\n")
            append("    \${EndIf}\n")
            append("    ClearErrors\n")
            append("    ExecWait '\"\$0\\Uninstall.exe\" /S \$2_?=\$0' \$1\n")
            append("    Delete \"\$0\\Uninstall.exe\"\n")
            append("    RMDir \"\$0\"\n")
            append("  \${EndIf}\n")
            append("SectionEnd\n\n")

            // Core application files section
            append("Section \"\$(Inst_SecCore)\" SecCore\n")
            append("  SectionIn RO\n")
            append("  SetRegView 64\n")
            if (shellContext != null) {
                append("  SetShellVarContext ").append(shellContext).append('\n')
            }
            append("  SetOutPath \"\$INSTDIR\"\n")
            append("  !insertmacro StopRunningCopy\n")
            config.customPreInstallNsi?.trim()?.takeIf { it.isNotEmpty() }?.let { snippet ->
                append("  ; --- customPreInstallNsi ---\n")
                snippet.lines().forEach { line -> append("  ").append(line).append('\n') }
            }
            append("  !include \"").append(escapeNsisPath(installFilesInclude)).append("\"\n")
            for ((absIconPath, stagedIconName) in assocIconFiles) {
                append("  File \"/oname=\$INSTDIR\\").append(escapeNsisString(stagedIconName))
                    .append("\" \"").append(escapeNsisPath(absIconPath)).append("\"\n")
            }
            append("  !ifdef PREBUILT_UNINSTALLER\n")
            append("    File \"/oname=\$INSTDIR\\Uninstall.exe\" \"\${PREBUILT_UNINSTALLER}\"\n")
            append("  !else\n")
            append("    WriteUninstaller \"\$INSTDIR\\Uninstall.exe\"\n")
            append("  !endif\n\n")

            // Add/Remove Programs (ARP) metadata
            append("  WriteRegStr \${UNINSTALL_ROOT} \"\${UNINSTALL_KEY}\" \"DisplayName\" \"\${APP_NAME}\"\n")
            append("  WriteRegStr \${UNINSTALL_ROOT} \"\${UNINSTALL_KEY}\" \"DisplayVersion\" \"\${APP_VERSION}\"\n")
            append("  WriteRegStr \${UNINSTALL_ROOT} \"\${UNINSTALL_KEY}\" \"Publisher\" \"\${PUBLISHER}\"\n")
            append("  WriteRegStr \${UNINSTALL_ROOT} \"\${UNINSTALL_KEY}\" \"DisplayIcon\" \"\$INSTDIR\\\${APP_EXE},0\"\n")
            append("  WriteRegStr \${UNINSTALL_ROOT} \"\${UNINSTALL_KEY}\" \"InstallLocation\" \"\$INSTDIR\"\n")
            append("  WriteRegStr \${UNINSTALL_ROOT} \"\${UNINSTALL_KEY}\" \"UninstallString\" '\"\$INSTDIR\\Uninstall.exe\"'\n")
            append("  WriteRegStr \${UNINSTALL_ROOT} \"\${UNINSTALL_KEY}\" \"QuietUninstallString\" '\"\$INSTDIR\\Uninstall.exe\" /S'\n")
            append("  WriteRegDWORD \${UNINSTALL_ROOT} \"\${UNINSTALL_KEY}\" \"EstimatedSize\" \${ESTIMATED_SIZE_KB}\n")
            append("  WriteRegDWORD \${UNINSTALL_ROOT} \"\${UNINSTALL_KEY}\" \"NoModify\" 1\n")
            append("  WriteRegDWORD \${UNINSTALL_ROOT} \"\${UNINSTALL_KEY}\" \"NoRepair\" 1\n")

            // URL schemes
            if (schemes.isNotEmpty()) {
                append('\n')
                for (scheme in schemes) {
                    val escScheme = escapeNsisString(scheme)
                    append("  WriteRegStr \${UNINSTALL_ROOT} \"Software\\Classes\\").append(escScheme)
                        .append("\" \"\" \"URL:\${APP_NAME} Protocol\"\n")
                    append("  WriteRegStr \${UNINSTALL_ROOT} \"Software\\Classes\\").append(escScheme)
                        .append("\" \"URL Protocol\" \"\"\n")
                    append("  WriteRegStr \${UNINSTALL_ROOT} \"Software\\Classes\\").append(escScheme)
                        .append("\\DefaultIcon\" \"\" '\"\$INSTDIR\\\${APP_EXE}\",0'\n")
                    append("  WriteRegStr \${UNINSTALL_ROOT} \"Software\\Classes\\").append(escScheme)
                        .append("\\shell\\open\\command\" \"\" '\"\$INSTDIR\\\${APP_EXE}\" \"%1\"'\n")
                }
            }

            // File associations
            if (fileAssociations.isNotEmpty()) {
                append('\n')
                for (assoc in fileAssociations) {
                    val extNoDot = assoc.extension.trim().trimStart('.')
                    val escExt = escapeNsisString(extNoDot)
                    val progId = escapeNsisString("$progIdBase.$extNoDot")
                    val escDesc = escapeNsisString(assoc.description.ifBlank { "$appName .$extNoDot file" })
                    val escMime = escapeNsisString(assoc.mimeType.trim())
                    val iconRegValue = assoc.iconFile?.takeIf(File::isFile)?.let { file ->
                        assocIconFiles[file.absolutePath]?.let { staged ->
                            "'\"\$INSTDIR\\${escapeNsisString(staged)}\"'"
                        }
                    } ?: "'\"\$INSTDIR\\\${APP_EXE}\",0'"

                    append("  WriteRegStr \${UNINSTALL_ROOT} \"Software\\Classes\\.").append(escExt)
                        .append("\" \"\" \"").append(progId).append("\"\n")
                    if (escMime.isNotEmpty()) {
                        append("  WriteRegStr \${UNINSTALL_ROOT} \"Software\\Classes\\.").append(escExt)
                            .append("\" \"Content Type\" \"").append(escMime).append("\"\n")
                    }
                    append("  WriteRegStr \${UNINSTALL_ROOT} \"Software\\Classes\\").append(progId)
                        .append("\" \"\" \"").append(escDesc).append("\"\n")
                    append("  WriteRegStr \${UNINSTALL_ROOT} \"Software\\Classes\\").append(progId)
                        .append("\\DefaultIcon\" \"\" ").append(iconRegValue).append('\n')
                    append("  WriteRegStr \${UNINSTALL_ROOT} \"Software\\Classes\\").append(progId)
                        .append("\\shell\\open\\command\" \"\" '\"\$INSTDIR\\\${APP_EXE}\" \"%1\"'\n")
                }
            }

            if (schemes.isNotEmpty() || fileAssociations.isNotEmpty()) {
                append("  System::Call 'shell32::SHChangeNotify(i 0x08000000, i 0, p 0, p 0)'\n")
            }

            config.customPostInstallNsi?.trim()?.takeIf { it.isNotEmpty() }?.let { snippet ->
                append("  ; --- customPostInstallNsi ---\n")
                snippet.lines().forEach { line -> append("  ").append(line).append('\n') }
            }
            append("SectionEnd\n\n")

            // Optional Start Menu shortcut section
            append("Section \"\$(Inst_SecStartMenu)\" SecStartMenu\n")
            if (shellContext != null) {
                append("  SetShellVarContext ").append(shellContext).append('\n')
            }
            if (startMenuDirPath != null) {
                append("  CreateDirectory \"").append(startMenuDirPath).append("\"\n")
            }
            append("  CreateShortcut \"").append(startMenuLinkPath)
                .append("\" \"\$INSTDIR\\\${APP_EXE}\" \"\" \"\$INSTDIR\\\${APP_EXE}\" 0 SW_SHOWNORMAL \"\" \"")
                .append(escapeNsisString(description)).append("\"\n")
            if (identifier.isNotEmpty()) {
                append("  !insertmacro SetShortcutAppUserModelId \"").append(startMenuLinkPath)
                    .append("\" \"\${APP_USER_MODEL_ID}\"\n")
            }
            append("SectionEnd\n\n")

            // Optional Desktop shortcut section
            if (config.desktopShortcut) {
                append("Section \"\$(Inst_SecDesktop)\" SecDesktop\n")
                if (shellContext != null) {
                    append("  SetShellVarContext ").append(shellContext).append('\n')
                }
                append("  CreateShortcut \"\$DESKTOP\\\${APP_NAME}.lnk\" \"\$INSTDIR\\\${APP_EXE}\" \"\" \"\$INSTDIR\\\${APP_EXE}\" 0\n")
                append("SectionEnd\n\n")
            }

            // Optional Autostart section
            if (config.autostartOption) {
                append("Section /o \"\$(Inst_SecAutostart)\" SecAutostart\n")
                append("  SetRegView 64\n")
                append("  WriteRegStr \${UNINSTALL_ROOT} \"Software\\Microsoft\\Windows\\CurrentVersion\\Run\" \"\${APP_NAME}\" '\"\$INSTDIR\\\${APP_EXE}\"'\n")
                append("SectionEnd\n\n")
            }

            // Component descriptions (for WIZARD mode)
            if (config.installerUi == NsisUiStyle.WIZARD) {
                append("!insertmacro MUI_FUNCTION_DESCRIPTION_BEGIN\n")
                append("  !insertmacro MUI_DESCRIPTION_TEXT \${SecCore} \"\$(Inst_DescCore)\"\n")
                append("  !insertmacro MUI_DESCRIPTION_TEXT \${SecStartMenu} \"\$(Inst_DescStartMenu)\"\n")
                if (config.desktopShortcut) {
                    append("  !insertmacro MUI_DESCRIPTION_TEXT \${SecDesktop} \"\$(Inst_DescDesktop)\"\n")
                }
                if (config.autostartOption) {
                    append("  !insertmacro MUI_DESCRIPTION_TEXT \${SecAutostart} \"\$(Inst_DescAutostart)\"\n")
                }
                append("!insertmacro MUI_FUNCTION_DESCRIPTION_END\n\n")
            }

            // .onInit (defined AFTER sections so section IDs exist)
            append("Function .onInit\n")
            append("  \${IfNot} \${RunningX64}\n")
            append("    MessageBox MB_OK|MB_ICONSTOP \"\$(Inst_Needs64Bit)\" /SD IDOK\n")
            append("    Abort\n")
            append("  \${EndIf}\n")
            append("  SetRegView 64\n")
            if (config.minWindowsBuild > 0) {
                append("  ReadRegStr \$0 HKLM \"SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion\" \"CurrentBuildNumber\"\n")
                append("  \${If} \$0 < \${MIN_WINDOWS_BUILD}\n")
                append("    MessageBox MB_OK|MB_ICONSTOP \"\$(Inst_NeedsWindows)\" /SD IDOK\n")
                append("    Abort\n")
                append("  \${EndIf}\n")
            }

            if (config.installMode == WindowsInstallMode.DUAL) {
                append("  StrCpy \$R7 \$INSTDIR\n")
                append("  !insertmacro MULTIUSER_INIT\n")
                append("  \${If} \$R7 != \"\"\n")
                append("    StrCpy \$INSTDIR \$R7\n")
                append("  \${EndIf}\n")
            } else if (shellContext != null) {
                append("  SetShellVarContext ").append(shellContext).append('\n')
            }

            // Upgrade detection: reuse prior InstallLocation unless /D= overrode $INSTDIR,
            // and preserve existing shortcut / autostart choices.
            append("  ReadRegStr \$0 \${UNINSTALL_ROOT} \"\${UNINSTALL_KEY}\" \"InstallLocation\"\n")
            append("  \${If} \$0 != \"\"\n")
            if (config.installMode != WindowsInstallMode.DUAL) {
                append("    \${If} \$INSTDIR == \"\${DEFAULT_INSTDIR}\"\n")
                append("      StrCpy \$INSTDIR \$0\n")
                append("    \${EndIf}\n")
            }
            append("    \${IfNot} \${FileExists} \"").append(startMenuLinkPath).append("\"\n")
            append("      !insertmacro UnselectSection \${SecStartMenu}\n")
            append("    \${EndIf}\n")
            if (config.desktopShortcut) {
                append("    \${IfNot} \${FileExists} \"\$DESKTOP\\\${APP_NAME}.lnk\"\n")
                append("      !insertmacro UnselectSection \${SecDesktop}\n")
                append("    \${EndIf}\n")
            }
            if (config.autostartOption) {
                append("    ReadRegStr \$1 \${UNINSTALL_ROOT} \"Software\\Microsoft\\Windows\\CurrentVersion\\Run\" \"\${APP_NAME}\"\n")
                append("    \${If} \$1 != \"\"\n")
                append("      !insertmacro SelectSection \${SecAutostart}\n")
                append("    \${Else}\n")
                append("      !insertmacro UnselectSection \${SecAutostart}\n")
                append("    \${EndIf}\n")
            }
            append("  \${EndIf}\n\n")

            // CLI option parsing: /NS and /NoShortcuts
            append("  \${GetParameters} \$R0\n")
            append("  ClearErrors\n")
            append("  \${GetOptions} \$R0 \"/NoShortcuts\" \$R1\n")
            append("  \${IfNot} \${Errors}\n")
            append("    !insertmacro UnselectSection \${SecStartMenu}\n")
            if (config.desktopShortcut) {
                append("    !insertmacro UnselectSection \${SecDesktop}\n")
            }
            append("  \${EndIf}\n")
            append("  ClearErrors\n")
            append("  \${GetOptions} \$R0 \"/NS\" \$R1\n")
            append("  \${IfNot} \${Errors}\n")
            append("    !insertmacro UnselectSection \${SecStartMenu}\n")
            if (config.desktopShortcut) {
                append("    !insertmacro UnselectSection \${SecDesktop}\n")
            }
            append("  \${EndIf}\n")
            append("FunctionEnd\n\n")

            // .onInstSuccess: supports /R, /Relaunch, and ONE_CLICK interactive auto-launch
            append("Function .onInstSuccess\n")
            append("  StrCpy \$R2 0\n")
            append("  \${GetParameters} \$R0\n")
            append("  ClearErrors\n")
            append("  \${GetOptions} \$R0 \"/Relaunch\" \$R1\n")
            append("  \${IfNot} \${Errors}\n")
            append("    StrCpy \$R2 1\n")
            append("  \${EndIf}\n")
            append("  ClearErrors\n")
            append("  \${GetOptions} \$R0 \"/R\" \$R1\n")
            append("  \${IfNot} \${Errors}\n")
            append("    StrCpy \$R2 1\n")
            append("  \${EndIf}\n")
            if (config.installerUi == NsisUiStyle.ONE_CLICK && config.launchAfterInstall) {
                append("  \${IfNot} \${Silent}\n")
                append("    StrCpy \$R2 1\n")
                append("  \${EndIf}\n")
            }
            append("  \${If} \$R2 = 1\n")
            append("    Call LaunchApp\n")
            append("  \${EndIf}\n")
            append("FunctionEnd\n\n")
            append("!endif ; EXTRACT_UNINSTALLER_ONLY\n\n")

            // 10. Uninstaller
            append("!ifndef PREBUILT_UNINSTALLER\n")
            append("Function un.onInit\n")
            append("  SetRegView 64\n")
            if (config.installMode == WindowsInstallMode.DUAL) {
                append("  !insertmacro MULTIUSER_UNINIT\n")
            } else if (shellContext != null) {
                append("  SetShellVarContext ").append(shellContext).append('\n')
            }
            append("FunctionEnd\n\n")

            append("Section \"Uninstall\"\n")
            append("  SetRegView 64\n")
            if (shellContext != null) {
                append("  SetShellVarContext ").append(shellContext).append('\n')
            }
            append("  !insertmacro StopRunningCopy\n\n")

            // Detect /Update switch (used during in-place upgrades)
            append("  StrCpy \$R8 0\n")
            append("  \${GetParameters} \$R0\n")
            append("  ClearErrors\n")
            append("  \${GetOptions} \$R0 \"/Update\" \$R1\n")
            append("  \${IfNot} \${Errors}\n")
            append("    StrCpy \$R8 1\n")
            append("  \${EndIf}\n\n")

            // Ask user whether to remove user data ONLY on interactive non-update uninstall (/SD IDNO)
            append("  StrCpy \$R7 0\n")
            if (appDataPaths.isNotEmpty() || preUninstallRemoveDataArg.isNotEmpty()) {
                append("  \${If} \$R8 = 0\n")
                append("  \${AndIfNot} \${Silent}\n")
                append("    MessageBox MB_YESNO|MB_ICONQUESTION \"\$(Inst_RemoveUserData)\" /SD IDNO IDNO keep_user_data\n")
                append("      StrCpy \$R7 1\n")
                append("    keep_user_data:\n")
                append("  \${EndIf}\n\n")
            }

            // Run pre-uninstall hook before removing app executable
            if (preUninstallArg.isNotEmpty()) {
                append("  \${If} \$R8 = 0\n")
                append("  \${AndIf} \${FileExists} \"\$INSTDIR\\\${APP_EXE}\"\n")
                if (preUninstallRemoveDataArg.isNotEmpty()) {
                    append("    \${If} \$R7 = 1\n")
                    append("      ExecWait '\"\$INSTDIR\\\${APP_EXE}\" ")
                        .append(escapeNsisString(preUninstallArg)).append(' ')
                        .append(escapeNsisString(preUninstallRemoveDataArg)).append("'\n")
                    append("    \${Else}\n")
                    append("      ExecWait '\"\$INSTDIR\\\${APP_EXE}\" ")
                        .append(escapeNsisString(preUninstallArg)).append("'\n")
                    append("    \${EndIf}\n")
                } else {
                    append("    ExecWait '\"\$INSTDIR\\\${APP_EXE}\" ")
                        .append(escapeNsisString(preUninstallArg)).append("'\n")
                }
                append("  \${EndIf}\n\n")
            }

            config.customPreUninstallNsi?.trim()?.takeIf { it.isNotEmpty() }?.let { snippet ->
                append("  ; --- customPreUninstallNsi ---\n")
                snippet.lines().forEach { line -> append("  ").append(line).append('\n') }
                append('\n')
            }

            // Remove shortcuts, autostart, URL schemes, and file associations when not updating in place
            append("  \${If} \$R8 = 0\n")
            append("    Delete \"").append(startMenuLinkPath).append("\"\n")
            if (startMenuDirPath != null) {
                append("    RMDir \"").append(startMenuDirPath).append("\"\n")
            }
            if (config.desktopShortcut) {
                append("    Delete \"\$DESKTOP\\\${APP_NAME}.lnk\"\n")
            }
            if (config.autostartOption) {
                append("    DeleteRegValue \${UNINSTALL_ROOT} \"Software\\Microsoft\\Windows\\CurrentVersion\\Run\" \"\${APP_NAME}\"\n")
            }
            for (scheme in schemes) {
                append("    DeleteRegKey \${UNINSTALL_ROOT} \"Software\\Classes\\")
                    .append(escapeNsisString(scheme)).append("\"\n")
            }
            for (assoc in fileAssociations) {
                val extNoDot = assoc.extension.trim().trimStart('.')
                val escExt = escapeNsisString(extNoDot)
                val progId = escapeNsisString("$progIdBase.$extNoDot")
                append("    ReadRegStr \$R4 \${UNINSTALL_ROOT} \"Software\\Classes\\.").append(escExt).append("\" \"\"\n")
                append("    \${If} \$R4 == \"").append(progId).append("\"\n")
                append("      DeleteRegKey \${UNINSTALL_ROOT} \"Software\\Classes\\.").append(escExt).append("\"\n")
                append("    \${EndIf}\n")
                append("    DeleteRegKey \${UNINSTALL_ROOT} \"Software\\Classes\\").append(progId).append("\"\n")
            }
            if (schemes.isNotEmpty() || fileAssociations.isNotEmpty()) {
                append("    System::Call 'shell32::SHChangeNotify(i 0x08000000, i 0, p 0, p 0)'\n")
            }
            append("  \${EndIf}\n\n")

            // Exact deterministic file removal (never RMDir /r "$INSTDIR")
            append("  !include \"").append(escapeNsisPath(uninstallFilesInclude)).append("\"\n")
            for ((_, stagedIconName) in assocIconFiles) {
                append("  Delete /REBOOTOK \"\$INSTDIR\\").append(escapeNsisString(stagedIconName)).append("\"\n")
            }
            append("  Delete /REBOOTOK \"\$INSTDIR\\Uninstall.exe\"\n")
            append("  RMDir /REBOOTOK \"\$INSTDIR\"\n")
            append("  DeleteRegKey \${UNINSTALL_ROOT} \"\${UNINSTALL_KEY}\"\n")

            // Optional user data removal (ONLY if interactive user explicitly confirmed)
            if (appDataPaths.isNotEmpty()) {
                append("\n  \${If} \$R7 = 1\n")
                for (dataPath in appDataPaths) {
                    append("    RMDir /r \"").append(dataPath).append("\"\n")
                }
                append("  \${EndIf}\n")
            }

            append("\n  \${If} \${RebootFlag}\n")
            append("    MessageBox MB_OK|MB_ICONINFORMATION \"\$(Inst_RebootToFinish)\" /SD IDOK\n")
            append("  \${EndIf}\n")
            append("SectionEnd\n")
            append("!endif ; PREBUILT_UNINSTALLER\n")
        }
    }
}
