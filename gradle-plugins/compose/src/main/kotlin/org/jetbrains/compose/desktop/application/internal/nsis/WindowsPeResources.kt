/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.desktop.application.internal.nsis

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.compose.internal.utils.OS
import org.jetbrains.compose.internal.utils.clearDirs
import org.jetbrains.compose.internal.utils.currentOS
import org.jetbrains.compose.internal.utils.ioFile
import org.jetbrains.compose.internal.utils.ioFileOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject

internal data class WindowsPeResourceConfig(
    val appName: String,
    val appVersion: String,
    val originalFilename: String,
    val vendor: String = "",
    val description: String = "",
    val copyright: String = "",
    val iconPath: String? = null,
    val manifestPath: String = "app.manifest"
)

internal object WindowsPeResources {

    /**
     * Locates `windres` (or `llvm-windres`) across Kotlin/Native `KONAN_DATA_DIR`, `~/.konan`, and `PATH`.
     */
    fun findWindres(
        konanDataDir: String? = System.getenv("KONAN_DATA_DIR"),
        userHome: String? = System.getProperty("user.home"),
        systemPath: String? = System.getenv("PATH"),
        os: OS = currentOS
    ): File? {
        val windresExeName = if (os == OS.Windows) "windres.exe" else "windres"
        val llvmWindresName = if (os == OS.Windows) "llvm-windres.exe" else "llvm-windres"

        val konanDirs = buildList {
            konanDataDir?.trim()?.takeIf { it.isNotEmpty() }?.let { add(File(it)) }
            userHome?.trim()?.takeIf { it.isNotEmpty() }?.let { add(File(it, ".konan")) }
        }.distinctBy { it.absolutePath }

        // 1. Check Kotlin/Native's bundled msys2-mingw-w64-x86_64-* toolchain
        for (konanDir in konanDirs) {
            val depsDir = konanDir.resolve("dependencies")
            if (!depsDir.isDirectory) continue
            val mingwDirs = depsDir.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("msys2-mingw-w64-x86_64") }
                ?.sortedByDescending { it.name }
                .orEmpty()
            for (mingwDir in mingwDirs) {
                val candidate = mingwDir.resolve("bin").resolve(windresExeName)
                if (candidate.isFile) return candidate
            }
            // Also check LLVM bundles in konan dependencies for llvm-windres
            val llvmDirs = depsDir.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("llvm-") }
                ?.sortedByDescending { it.name }
                .orEmpty()
            for (llvmDir in llvmDirs) {
                val candidate = llvmDir.resolve("bin").resolve(llvmWindresName)
                if (candidate.isFile) return candidate
            }
        }

        // 2. Check PATH for llvm-windres, windres, or cross mingw windres
        if (!systemPath.isNullOrBlank()) {
            val candidates = if (os == OS.Windows) {
                listOf(llvmWindresName, windresExeName)
            } else {
                listOf(llvmWindresName, "x86_64-w64-mingw32-windres", windresExeName)
            }
            val pathEntries = systemPath.split(File.pathSeparatorChar)
                .map { it.trim().trim('"') }
                .filter { it.isNotEmpty() }
            for (toolName in candidates) {
                for (dir in pathEntries) {
                    val file = File(dir, toolName)
                    if (file.isFile) return file
                }
            }
        }

        return null
    }

    /**
     * Generates a modern Windows application manifest (`asInvoker`, Windows 10/11 compatibility,
     * `PerMonitorV2` DPI awareness, and Common Controls v6).
     */
    fun generateApplicationManifest(): String = """
        |<?xml version="1.0" encoding="utf-8"?>
        |<assembly manifestVersion="1.0" xmlns="urn:schemas-microsoft-com:asm.v1">
        |  <trustInfo xmlns="urn:schemas-microsoft-com:asm.v2">
        |    <security>
        |      <requestedPrivileges xmlns="urn:schemas-microsoft-com:asm.v3">
        |        <requestedExecutionLevel level="asInvoker" uiAccess="false" />
        |      </requestedPrivileges>
        |    </security>
        |  </trustInfo>
        |  <compatibility xmlns="urn:schemas-microsoft-com:compatibility.v1">
        |    <application>
        |      <supportedOS Id="{8e0f7a12-bfb3-4fe8-b9a5-48fd50a15a9a}" />
        |    </application>
        |  </compatibility>
        |  <application xmlns="urn:schemas-microsoft-com:asm.v3">
        |    <windowsSettings>
        |      <dpiAwareness xmlns="http://schemas.microsoft.com/SMI/2016/WindowsSettings">PerMonitorV2</dpiAwareness>
        |    </windowsSettings>
        |  </application>
        |  <dependency>
        |    <dependentAssembly>
        |      <assemblyIdentity type="win32" name="Microsoft.Windows.Common-Controls" version="6.0.0.0"
        |        processorArchitecture="*" publicKeyToken="6595b64144ccf1df" language="*" />
        |    </dependentAssembly>
        |  </dependency>
        |</assembly>
        |""".trimMargin()

    fun escapeRcString(raw: String): String = buildString(raw.length + 8) {
        for (ch in raw) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\r' -> append("\\r")
                '\n' -> append("\\n")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    fun escapeRcPath(path: String): String =
        escapeRcString(path.replace('\\', '/'))

    /**
     * Generates a Windows `.rc` script embedding the icon (when present), `RT_MANIFEST` (type 24, id 1),
     * and `VS_VERSION_INFO VERSIONINFO`.
     */
    fun generateResourceScript(config: WindowsPeResourceConfig): String {
        val name = config.appName.trim().ifEmpty { "Application" }
        val version = config.appVersion.trim().ifEmpty { "1.0.0" }
        val versionParts = NsisScriptGenerator.normalizePeVersionParts(version)
        val versionComma = versionParts.joinToString(", ")
        val company = config.vendor.trim().ifEmpty { name }
        val fileDesc = config.description.trim().ifEmpty { name }
        val copyright = config.copyright.trim()
        val origName = config.originalFilename.trim().ifEmpty {
            if (name.endsWith(".exe", ignoreCase = true)) name else "$name.exe"
        }

        return buildString {
            append("// Auto-generated Windows PE resource script\n")
            append("#ifndef VS_VERSION_INFO\n")
            append("#define VS_VERSION_INFO 1\n")
            append("#endif\n")
            append("#ifndef VS_FFI_FILEFLAGSMASK\n")
            append("#define VS_FFI_FILEFLAGSMASK 0x0000003FL\n")
            append("#endif\n")
            append("#ifndef VOS_NT_WINDOWS32\n")
            append("#define VOS_NT_WINDOWS32 0x00040004L\n")
            append("#endif\n")
            append("#ifndef VFT_APP\n")
            append("#define VFT_APP 0x00000001L\n")
            append("#endif\n")
            append("#ifndef VFT2_UNKNOWN\n")
            append("#define VFT2_UNKNOWN 0x00000000L\n")
            append("#endif\n\n")

            if (!config.iconPath.isNullOrBlank()) {
                append("1 ICON \"").append(escapeRcPath(config.iconPath)).append("\"\n")
            }
            append("1 24 \"").append(escapeRcPath(config.manifestPath)).append("\"\n\n")

            append("VS_VERSION_INFO VERSIONINFO\n")
            append("FILEVERSION ").append(versionComma).append('\n')
            append("PRODUCTVERSION ").append(versionComma).append('\n')
            append("FILEFLAGSMASK VS_FFI_FILEFLAGSMASK\n")
            append("FILEFLAGS 0\n")
            append("FILEOS VOS_NT_WINDOWS32\n")
            append("FILETYPE VFT_APP\n")
            append("FILESUBTYPE VFT2_UNKNOWN\n")
            append("BEGIN\n")
            append("  BLOCK \"StringFileInfo\"\n")
            append("  BEGIN\n")
            append("    BLOCK \"040904b0\"\n")
            append("    BEGIN\n")
            append("      VALUE \"CompanyName\", \"").append(escapeRcString(company)).append("\"\n")
            append("      VALUE \"FileDescription\", \"").append(escapeRcString(fileDesc)).append("\"\n")
            append("      VALUE \"FileVersion\", \"").append(escapeRcString(version)).append("\"\n")
            append("      VALUE \"InternalName\", \"").append(escapeRcString(name)).append("\"\n")
            if (copyright.isNotEmpty()) {
                append("      VALUE \"LegalCopyright\", \"").append(escapeRcString(copyright)).append("\"\n")
            }
            append("      VALUE \"OriginalFilename\", \"").append(escapeRcString(origName)).append("\"\n")
            append("      VALUE \"ProductName\", \"").append(escapeRcString(name)).append("\"\n")
            append("      VALUE \"ProductVersion\", \"").append(escapeRcString(version)).append("\"\n")
            append("    END\n")
            append("  END\n")
            append("  BLOCK \"VarFileInfo\"\n")
            append("  BEGIN\n")
            append("    VALUE \"Translation\", 0x409, 1200\n")
            append("  END\n")
            append("END\n")
        }
    }
}

/**
 * Compiles `app.manifest`, `VS_VERSION_INFO`, and optional `.ico` into a COFF `pe-x86-64`
 * resource object file suitable for linking into Kotlin/Native `mingwX64` executables.
 */
@DisableCachingByDefault(because = "Invokes local windres toolchain to compile PE COFF resources")
abstract class CompileNativeWindowsResourcesTask : DefaultTask() {
    @get:Inject
    protected abstract val execOperations: ExecOperations

    @get:Inject
    protected abstract val fileOperations: FileSystemOperations

    @get:Input
    abstract val appName: Property<String>

    @get:Input
    abstract val appVersion: Property<String>

    @get:Input
    @get:Optional
    abstract val vendor: Property<String>

    @get:Input
    @get:Optional
    abstract val appDescription: Property<String>

    @get:Input
    @get:Optional
    abstract val copyright: Property<String>

    @get:Input
    @get:Optional
    abstract val originalFilename: Property<String>

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val iconFile: RegularFileProperty

    @get:Input
    @get:Optional
    abstract val konanDataDirEnv: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:OutputFile
    abstract val compiledResourceFile: RegularFileProperty

    @TaskAction
    fun compileResources() {
        val workDir = outputDir.ioFile
        fileOperations.clearDirs(workDir)

        val windres = WindowsPeResources.findWindres(
            konanDataDir = konanDataDirEnv.orNull
        ) ?: error(
            "Could not locate windres (or llvm-windres) to compile Windows PE resources. " +
                "Checked KONAN_DATA_DIR (${konanDataDirEnv.orNull ?: "<unset>"}), ~/.konan, and PATH. " +
                "You can disable PE resource embedding with `compose.nativeDesktop.windows.embedPeResources.set(false)`."
        )

        val manifestFile = workDir.resolve("app.manifest")
        manifestFile.writeText(WindowsPeResources.generateApplicationManifest(), Charsets.UTF_8)

        val stagedIconName = iconFile.ioFileOrNull?.takeIf { it.isFile }?.let { src ->
            val targetIcon = workDir.resolve("app.ico")
            src.copyTo(targetIcon, overwrite = true)
            targetIcon.name
        }

        val name = appName.get().trim().ifEmpty { "Application" }
        val origName = originalFilename.orNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (name.endsWith(".exe", ignoreCase = true)) name else "$name.exe"

        val rcFile = workDir.resolve("app.rc")
        val rcContent = WindowsPeResources.generateResourceScript(
            WindowsPeResourceConfig(
                appName = name,
                appVersion = appVersion.get().trim().ifEmpty { "1.0.0" },
                originalFilename = origName,
                vendor = vendor.orNull.orEmpty(),
                description = appDescription.orNull.orEmpty(),
                copyright = copyright.orNull.orEmpty(),
                iconPath = stagedIconName,
                manifestPath = manifestFile.name
            )
        )
        rcFile.writeText(rcContent, Charsets.UTF_8)

        val outRes = compiledResourceFile.ioFile
        outRes.parentFile?.mkdirs()

        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val result = execOperations.exec { spec ->
            spec.executable = windres.absolutePath
            spec.workingDir = workDir
            spec.args(
                "-c", "65001",
                "--input", rcFile.absolutePath,
                "--output", outRes.absolutePath,
                "-O", "coff",
                "-F", "pe-x86-64",
                "-I", workDir.absolutePath
            )
            // GNU windres spawns gcc preprocessor via PATH; prepend windres's own bin directory.
            val toolBinDir = windres.parentFile?.absolutePath
            if (!toolBinDir.isNullOrEmpty()) {
                val envCopy = LinkedHashMap<String, Any>()
                val existingPathKey = System.getenv().keys.firstOrNull { it.equals("PATH", ignoreCase = true) } ?: "PATH"
                val existingPath = System.getenv(existingPathKey).orEmpty()
                envCopy[existingPathKey] = if (existingPath.isEmpty()) {
                    toolBinDir
                } else {
                    "$toolBinDir${File.pathSeparator}$existingPath"
                }
                spec.environment(envCopy)
            }
            spec.standardOutput = stdout
            spec.errorOutput = stderr
            spec.isIgnoreExitValue = true
        }

        if (result.exitValue != 0 || !outRes.isFile) {
            error(
                buildString {
                    appendLine("windres failed with exit code ${result.exitValue}")
                    appendLine("Executable: ${windres.absolutePath}")
                    val outText = stdout.toString(Charsets.UTF_8.name()).trim()
                    val errText = stderr.toString(Charsets.UTF_8.name()).trim()
                    if (outText.isNotEmpty()) appendLine("stdout:\n$outText")
                    if (errText.isNotEmpty()) appendLine("stderr:\n$errText")
                }
            )
        }
    }
}
