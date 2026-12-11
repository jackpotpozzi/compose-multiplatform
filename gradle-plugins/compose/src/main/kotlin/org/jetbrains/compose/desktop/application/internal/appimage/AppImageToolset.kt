/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.desktop.application.internal.appimage

import de.undercouch.gradle.tasks.download.Download
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.TaskProvider
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.compose.desktop.application.internal.nsis.NsisToolset
import org.jetbrains.compose.internal.utils.OS
import org.jetbrains.compose.internal.utils.currentOS
import org.jetbrains.compose.internal.utils.ioFile
import org.jetbrains.compose.internal.utils.ioFileOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject

/**
 * Toolchain helper for producing Linux Type-2 AppImages with two engines:
 * 1. `appimagetool` (when configured or available on `PATH`).
 * 2. Zero-FUSE universal builder combining `mksquashfs` + SHA-256 verified official
 *    `AppImage/type2-runtime` ELF binary (works in WSL2, containers, and headless CI).
 */
internal object AppImageToolset {
    const val TYPE2_RUNTIME_RELEASE = "20251108"
    const val TYPE2_RUNTIME_URL =
        "https://github.com/AppImage/type2-runtime/releases/download/$TYPE2_RUNTIME_RELEASE/runtime-x86_64"
    const val TYPE2_RUNTIME_SHA256 =
        "2fca8b443c92510f1483a883f60061ad09b46b978b2631c807cd873a47ec260d"

    const val DOWNLOAD_APPIMAGE_RUNTIME_TASK_NAME = "downloadAppImageRuntime"
    const val APPIMAGE_TOOL_PROPERTY = "compose.desktop.application.appImageToolPath"
    const val APPIMAGE_RUNTIME_PROPERTY = "compose.desktop.application.appImageRuntimePath"
    const val DOWNLOAD_APPIMAGE_RUNTIME_PROPERTY = "compose.desktop.application.downloadAppImageRuntime"

    private const val ELF_HEADER_SIZE = 64
    private const val ELF_CLASS_64 = 2.toByte()
    private const val ELF_DATA_LSB = 1.toByte()
    private const val UPD_INFO_SECTION_NAME = ".upd_info"

    fun findExecutableOnPath(
        name: String,
        systemPath: String? = System.getenv("PATH"),
        extraDirs: List<String> = emptyList()
    ): File? {
        val searchDirs = buildList {
            if (!systemPath.isNullOrBlank()) {
                systemPath.split(File.pathSeparatorChar)
                    .map { it.trim().trim('"') }
                    .filter { it.isNotEmpty() }
                    .forEach(::add)
            }
            addAll(extraDirs)
        }
        for (dir in searchDirs) {
            val candidate = File(dir, name)
            if (candidate.isFile && candidate.canExecute()) return candidate
        }
        return null
    }

    fun findAppImageTool(
        explicitTool: File? = null,
        gradlePropertyPath: String? = null,
        systemPath: String? = System.getenv("PATH")
    ): File? {
        explicitTool?.takeIf { it.isFile }?.let { return it }
        gradlePropertyPath?.trim()?.takeIf { it.isNotEmpty() }?.let { path ->
            File(path).takeIf { it.isFile }?.let { return it }
        }
        return findExecutableOnPath("appimagetool", systemPath)
            ?: findExecutableOnPath("appimagetool-x86_64.AppImage", systemPath)
    }

    fun findMkSquashFs(systemPath: String? = System.getenv("PATH")): File? =
        findExecutableOnPath(
            name = "mksquashfs",
            systemPath = systemPath,
            extraDirs = listOf("/usr/bin", "/usr/sbin", "/sbin", "/usr/local/bin")
        )

    fun findDesktopFileValidate(systemPath: String? = System.getenv("PATH")): File? =
        findExecutableOnPath(
            name = "desktop-file-validate",
            systemPath = systemPath,
            extraDirs = listOf("/usr/bin", "/usr/local/bin")
        )

    /**
     * Checks that [bytes] starts with a valid little-endian ELF64 header (`0x7F 'E' 'L' 'F'`, class 64, LSB).
     */
    fun isElf64Binary(bytes: ByteArray): Boolean =
        bytes.size >= ELF_HEADER_SIZE &&
            bytes[0] == 0x7F.toByte() &&
            bytes[1] == 'E'.code.toByte() &&
            bytes[2] == 'L'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[4] == ELF_CLASS_64 &&
            bytes[5] == ELF_DATA_LSB

    internal data class ElfSectionSlice(val offset: Int, val size: Int)

    /**
     * Locates an ELF64 section by [sectionName] (e.g., `".upd_info"`) using the ELF section header table.
     */
    fun findElf64Section(bytes: ByteArray, sectionName: String): ElfSectionSlice? {
        if (!isElf64Binary(bytes)) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val eShoff = buf.getLong(40)
        val eShentsize = buf.getShort(58).toInt() and 0xFFFF
        val eShnum = buf.getShort(60).toInt() and 0xFFFF
        val eShstrndx = buf.getShort(62).toInt() and 0xFFFF

        if (eShoff <= 0L || eShentsize < 64 || eShnum <= 0 || eShstrndx >= eShnum) return null
        val shTableEnd = eShoff + eShentsize.toLong() * eShnum.toLong()
        if (shTableEnd > bytes.size.toLong()) return null

        val strSecHeaderPos = (eShoff + eShentsize.toLong() * eShstrndx.toLong()).toInt()
        val strTabOffset = buf.getLong(strSecHeaderPos + 24)
        val strTabSize = buf.getLong(strSecHeaderPos + 32)
        if (strTabOffset < 0 || strTabSize <= 0 || strTabOffset + strTabSize > bytes.size.toLong()) return null

        val targetBytes = sectionName.toByteArray(Charsets.US_ASCII)
        for (idx in 0 until eShnum) {
            val secPos = (eShoff + eShentsize.toLong() * idx.toLong()).toInt()
            val shName = buf.getInt(secPos)
            if (shName < 0 || shName >= strTabSize) continue
            val nameStart = (strTabOffset + shName).toInt()
            if (matchesNullTerminatedAscii(bytes, nameStart, (strTabOffset + strTabSize).toInt(), targetBytes)) {
                val secOffset = buf.getLong(secPos + 24)
                val secSize = buf.getLong(secPos + 32)
                if (secOffset >= 0 && secSize >= 0 && secOffset + secSize <= bytes.size.toLong()) {
                    return ElfSectionSlice(secOffset.toInt(), secSize.toInt())
                }
            }
        }
        return null
    }

    private fun matchesNullTerminatedAscii(
        data: ByteArray,
        start: Int,
        limit: Int,
        expected: ByteArray
    ): Boolean {
        if (start + expected.size >= limit) return false
        for (i in expected.indices) {
            if (data[start + i] != expected[i]) return false
        }
        return data[start + expected.size] == 0.toByte()
    }

    /**
     * Embeds an AppImage update information string into the `.upd_info` ELF64 section of [runtimeBytes].
     */
    fun embedElfUpdateInfo(runtimeBytes: ByteArray, updateInfo: String): ByteArray {
        val slice = findElf64Section(runtimeBytes, UPD_INFO_SECTION_NAME)
            ?: error("AppImage runtime binary does not contain a '$UPD_INFO_SECTION_NAME' ELF64 section")
        val infoBytes = updateInfo.toByteArray(Charsets.UTF_8)
        require(infoBytes.size < slice.size) {
            "appImageUpdateInfo (${infoBytes.size} bytes) exceeds '$UPD_INFO_SECTION_NAME' capacity (${slice.size - 1} bytes)"
        }
        val patched = runtimeBytes.copyOf()
        java.util.Arrays.fill(patched, slice.offset, slice.offset + slice.size, 0.toByte())
        System.arraycopy(infoBytes, 0, patched, slice.offset, infoBytes.size)
        return patched
    }

    /**
     * Concatenates a Type-2 AppImage ELF runtime with a SquashFS filesystem image, optionally
     * patching `.upd_info`, and marks the resulting `.AppImage` executable (`0755`).
     */
    fun assembleType2AppImage(
        runtimeFile: File,
        squashFsFile: File,
        outputAppImage: File,
        updateInfo: String? = null,
        expectedRuntimeSha256: String? = null
    ) {
        require(runtimeFile.isFile) { "AppImage runtime does not exist: ${runtimeFile.absolutePath}" }
        require(squashFsFile.isFile) { "SquashFS payload does not exist: ${squashFsFile.absolutePath}" }

        if (!expectedRuntimeSha256.isNullOrBlank()) {
            val actualSha = NsisToolset.sha256Hex(runtimeFile)
            val expected = expectedRuntimeSha256.trim().lowercase()
            if (actualSha != expected) {
                runtimeFile.delete()
                error(
                    "SHA-256 verification failed for ${runtimeFile.name}:\n" +
                        "  expected: $expected\n" +
                        "  actual:   $actualSha"
                )
            }
        }

        var runtimeBytes = runtimeFile.readBytes()
        require(isElf64Binary(runtimeBytes)) {
            "Invalid Type-2 AppImage runtime (missing ELF64 header): ${runtimeFile.absolutePath}"
        }

        val trimmedUpdateInfo = updateInfo?.trim().orEmpty()
        if (trimmedUpdateInfo.isNotEmpty()) {
            runtimeBytes = embedElfUpdateInfo(runtimeBytes, trimmedUpdateInfo)
        }

        outputAppImage.parentFile?.mkdirs()
        outputAppImage.outputStream().buffered().use { out ->
            out.write(runtimeBytes)
            squashFsFile.inputStream().buffered().use { sqfs ->
                sqfs.copyTo(out)
            }
        }
        outputAppImage.setExecutable(true, false)
    }

    /**
     * Lazily registers the managed Type-2 AppImage runtime download task on [Project.getRootProject].
     * Only executes if a Linux AppImage task runs and neither `appimagetool` nor a cached runtime exists.
     */
    fun registerManagedRuntimeDownloadIfEnabled(project: Project): Pair<TaskProvider<Download>, File>? {
        val downloadFlag = project.providers.gradleProperty(DOWNLOAD_APPIMAGE_RUNTIME_PROPERTY).orNull
        if (downloadFlag.equals("false", ignoreCase = true)) return null

        val root = project.rootProject
        val cacheDir = project.gradle.gradleUserHomeDir.resolve("compose-jb/appimage")
        val runtimeFile = cacheDir.resolve("runtime-x86_64-$TYPE2_RUNTIME_RELEASE")
        val toolProp = project.providers.gradleProperty(APPIMAGE_TOOL_PROPERTY).orNull
        val runtimeProp = project.providers.gradleProperty(APPIMAGE_RUNTIME_PROPERTY).orNull

        val downloadTaskProvider: TaskProvider<Download> =
            if (root.tasks.names.contains(DOWNLOAD_APPIMAGE_RUNTIME_TASK_NAME)) {
                root.tasks.named(DOWNLOAD_APPIMAGE_RUNTIME_TASK_NAME, Download::class.java)
            } else {
                root.tasks.register(DOWNLOAD_APPIMAGE_RUNTIME_TASK_NAME, Download::class.java) { dl ->
                    dl.src(TYPE2_RUNTIME_URL)
                    dl.dest(runtimeFile)
                    dl.overwrite(false)
                    dl.onlyIf {
                        !runtimeFile.isFile &&
                            (runtimeProp.isNullOrBlank() || !File(runtimeProp).isFile) &&
                            findAppImageTool(gradlePropertyPath = toolProp) == null
                    }
                }
            }

        return downloadTaskProvider to runtimeFile
    }
}

/**
 * Packages a staged Linux AppDir into a self-contained Type-2 `.AppImage` executable.
 * Uses `appimagetool` when installed, or falls back to a zero-FUSE universal builder
 * (`mksquashfs` + SHA-256 verified static `AppImage/type2-runtime`).
 */
@DisableCachingByDefault(because = "Packages Linux AppDir into Type-2 AppImage using platform tools")
abstract class PackageNativeLinuxAppImageTask : DefaultTask() {
    @get:Inject
    protected abstract val execOperations: ExecOperations

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val appDir: DirectoryProperty

    @get:Input
    abstract val appImageEnabled: Property<Boolean>

    @get:Input
    abstract val compression: Property<String>

    @get:Input
    @get:Optional
    abstract val updateInfo: Property<String>

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val appImageToolPath: RegularFileProperty

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val appImageRuntimePath: RegularFileProperty

    @get:Input
    @get:Optional
    abstract val appImageToolProperty: Property<String>

    @get:Input
    @get:Optional
    abstract val appImageRuntimeProperty: Property<String>

    @get:Internal
    abstract val managedRuntimeFile: RegularFileProperty

    @get:OutputFile
    abstract val outputAppImage: RegularFileProperty

    @TaskAction
    fun packageAppImage() {
        if (!appImageEnabled.getOrElse(true)) {
            logger.lifecycle("Skipping AppImage creation (compose.nativeDesktop.linux.appImageEnabled = false).")
            return
        }

        val inputAppDir = appDir.ioFile
        require(inputAppDir.isDirectory) { "Linux AppDir does not exist: ${inputAppDir.absolutePath}" }
        val outFile = outputAppImage.ioFile
        outFile.parentFile?.mkdirs()

        val comp = compression.orNull?.trim()?.ifEmpty { "zstd" } ?: "zstd"
        val updInfo = updateInfo.orNull?.trim().orEmpty()

        // Engine 1: appimagetool (if explicitly configured or available on PATH)
        val appImageTool = AppImageToolset.findAppImageTool(
            explicitTool = appImageToolPath.ioFileOrNull,
            gradlePropertyPath = appImageToolProperty.orNull
        )
        if (appImageTool != null) {
            runAppImageTool(appImageTool, inputAppDir, outFile, comp, updInfo)
            outFile.setExecutable(true, false)
            logger.lifecycle("The Linux Type-2 AppImage (via appimagetool) is written to ${outFile.canonicalPath}")
            return
        }

        // Engine 2: Zero-FUSE universal builder (mksquashfs + static type2-runtime ELF)
        val mkSquashFs = AppImageToolset.findMkSquashFs() ?: error(
            buildString {
                appendLine("Could not create Linux AppImage: neither `appimagetool` nor `mksquashfs` was found on PATH.")
                if (currentOS != OS.Linux) {
                    append("Linux AppImage packaging requires running on Linux (or WSL2) with `mksquashfs` (squashfs-tools) or `appimagetool`.")
                } else {
                    append("Install `squashfs-tools` (e.g., `sudo apt install squashfs-tools`) or configure `compose.nativeDesktop.linux.appImageToolPath`.")
                }
            }
        )

        val explicitRuntime = appImageRuntimePath.ioFileOrNull?.takeIf { it.isFile }
            ?: appImageRuntimeProperty.orNull?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }
        val managedRuntime = managedRuntimeFile.ioFileOrNull?.takeIf { it.isFile }
        val (runtimeFile, expectedSha) = when {
            explicitRuntime != null -> explicitRuntime to null
            managedRuntime != null -> managedRuntime to AppImageToolset.TYPE2_RUNTIME_SHA256
            else -> error(
                "Could not locate Type-2 AppImage runtime binary (runtime-x86_64). " +
                    "Set `compose.nativeDesktop.linux.appImageRuntimePath`, `-P${AppImageToolset.APPIMAGE_RUNTIME_PROPERTY}`, " +
                    "or enable managed download (`-P${AppImageToolset.DOWNLOAD_APPIMAGE_RUNTIME_PROPERTY}=true`)."
            )
        }

        val tempSqfs = File.createTempFile("compose-appimage-", ".sqfs", outFile.parentFile)
        try {
            tempSqfs.delete()
            runMkSquashFs(mkSquashFs, inputAppDir, tempSqfs, comp)
            AppImageToolset.assembleType2AppImage(
                runtimeFile = runtimeFile,
                squashFsFile = tempSqfs,
                outputAppImage = outFile,
                updateInfo = updInfo.ifEmpty { null },
                expectedRuntimeSha256 = expectedSha
            )
        } finally {
            tempSqfs.delete()
        }

        logger.lifecycle("The Linux Type-2 AppImage is written to ${outFile.canonicalPath}")
    }

    private fun runAppImageTool(
        appImageTool: File,
        inputAppDir: File,
        outFile: File,
        comp: String,
        updInfo: String
    ) {
        val args = mutableListOf<String>()
        if (comp.isNotEmpty()) {
            args.add("--comp")
            args.add(comp)
        }
        if (updInfo.isNotEmpty()) {
            args.add("-u")
            args.add(updInfo)
        }
        args.add(inputAppDir.absolutePath)
        args.add(outFile.absolutePath)

        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val result = execOperations.exec { spec ->
            spec.executable = appImageTool.absolutePath
            spec.args(args)
            spec.environment("ARCH", "x86_64")
            spec.environment("APPIMAGE_EXTRACT_AND_RUN", "1")
            spec.standardOutput = stdout
            spec.errorOutput = stderr
            spec.isIgnoreExitValue = true
        }
        if (result.exitValue != 0 || !outFile.isFile) {
            error(
                "appimagetool failed (exit=${result.exitValue}):\n" +
                    stdout.toString(Charsets.UTF_8.name()) + "\n" +
                    stderr.toString(Charsets.UTF_8.name())
            )
        }
    }

    private fun runMkSquashFs(
        mkSquashFs: File,
        inputAppDir: File,
        tempSqfs: File,
        preferredComp: String
    ) {
        fun tryPack(comp: String): Pair<Int, String> {
            tempSqfs.delete()
            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()
            val result = execOperations.exec { spec ->
                spec.executable = mkSquashFs.absolutePath
                spec.args(
                    inputAppDir.absolutePath,
                    tempSqfs.absolutePath,
                    "-root-owned",
                    "-noappend",
                    "-comp",
                    comp
                )
                spec.standardOutput = stdout
                spec.errorOutput = stderr
                spec.isIgnoreExitValue = true
            }
            val combined = (stdout.toString(Charsets.UTF_8.name()) + "\n" + stderr.toString(Charsets.UTF_8.name())).trim()
            return result.exitValue to combined
        }

        val (exitCode, output) = tryPack(preferredComp)
        if (exitCode == 0 && tempSqfs.isFile) return

        // Fallback from zstd to gzip when older squashfs-tools lacks zstd support.
        if (preferredComp.equals("zstd", ignoreCase = true)) {
            logger.warn("mksquashfs with '-comp zstd' failed (exit=$exitCode); retrying with '-comp gzip'.")
            val (fallbackExit, fallbackOutput) = tryPack("gzip")
            if (fallbackExit == 0 && tempSqfs.isFile) return
            error("mksquashfs failed (zstd exit=$exitCode, gzip exit=$fallbackExit):\n$output\n$fallbackOutput")
        }

        error("mksquashfs failed (exit=$exitCode):\n$output")
    }
}
