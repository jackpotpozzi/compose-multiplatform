/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.desktop.application.internal.nsis

import de.undercouch.gradle.tasks.download.Download
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.TaskProvider
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.compose.internal.utils.OS
import org.jetbrains.compose.internal.utils.clearDirs
import org.jetbrains.compose.internal.utils.currentOS
import org.jetbrains.compose.internal.utils.ioFile
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject

/**
 * Managed NSIS 3.x toolchain locator and downloader replacing WiX Toolset 3.11.
 *
 * Resolution order:
 * 1. Explicit `toolDir` / `-Pcompose.desktop.application.nsisPath=<dir>` / `NSIS_PATH` env var.
 * 2. Auto-detect `makensis.exe` (Windows) or `makensis` (Linux/macOS) on `PATH`,
 *    plus standard Windows install directories (`D:\NSIS`, `C:\Program Files (x86)\NSIS`, `C:\Program Files\NSIS`).
 * 3. Managed download & SHA-256 verified archive cached in `~/.gradle/compose-jb/nsis-3.11/`.
 */
internal object NsisToolset {
    const val NSIS_VERSION = "3.11"
    const val NSIS_DOWNLOAD_URL =
        "https://sourceforge.net/projects/nsis/files/NSIS%203/3.11/nsis-3.11.zip/download"
    const val NSIS_ARCHIVE_SHA256 =
        "c7d27f780ddb6cffb4730138cd1591e841f4b7edb155856901cdf5f214394fa1"

    const val NSIS_PATH_PROPERTY = "compose.desktop.application.nsisPath"
    const val NSIS_PATH_ENV_VAR = "NSIS_PATH"
    const val DOWNLOAD_NSIS_PROPERTY = "compose.desktop.application.downloadNsis"

    const val DOWNLOAD_NSIS_TASK_NAME = "downloadNsis"
    const val UNZIP_NSIS_TASK_NAME = "unzipNsis"

    val STANDARD_WINDOWS_DIRS: List<String> = listOf(
        """D:\NSIS""",
        """C:\Program Files (x86)\NSIS""",
        """C:\Program Files\NSIS"""
    )

    fun makensisFileName(os: OS = currentOS): String =
        if (os == OS.Windows) "makensis.exe" else "makensis"

    /**
     * Checks whether [dirOrExe] is `makensis` itself or a directory containing `makensis`
     * (directly, in `bin/`, or in a single unpacked `nsis-*` subdirectory).
     */
    fun findMakensisInPath(dirOrExe: File?, os: OS = currentOS): File? {
        if (dirOrExe == null || !dirOrExe.exists()) return null
        val exeName = makensisFileName(os)
        if (dirOrExe.isFile) {
            return dirOrExe.takeIf {
                it.name.equals(exeName, ignoreCase = os == OS.Windows) ||
                    it.name.equals("makensis", ignoreCase = true)
            }
        }
        val directCandidates = listOf(
            dirOrExe.resolve(exeName),
            dirOrExe.resolve("bin").resolve(exeName),
            dirOrExe.resolve("Bin").resolve(exeName)
        )
        directCandidates.firstOrNull { it.isFile }?.let { return it }

        // Handle zip archives containing a top-level `nsis-3.11/` folder.
        dirOrExe.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("nsis", ignoreCase = true) }
            ?.sortedBy { it.name }
            ?.forEach { sub ->
                sub.resolve(exeName).takeIf { it.isFile }?.let { return it }
            }

        return null
    }

    /**
     * Resolves an already-installed `makensis` executable without triggering downloads.
     */
    fun findInstalledMakensis(
        explicitToolDir: File? = null,
        gradlePropertyPath: String? = null,
        envNsisPath: String? = null,
        systemPath: String? = System.getenv("PATH"),
        standardWindowsDirs: List<File> = STANDARD_WINDOWS_DIRS.map(::File),
        os: OS = currentOS
    ): File? {
        // 1. Explicit toolDir -> Gradle property -> NSIS_PATH env var
        findMakensisInPath(explicitToolDir, os)?.let { return it }
        gradlePropertyPath?.trim()?.takeIf { it.isNotEmpty() }?.let { path ->
            findMakensisInPath(File(path), os)?.let { return it }
        }
        envNsisPath?.trim()?.takeIf { it.isNotEmpty() }?.let { path ->
            findMakensisInPath(File(path), os)?.let { return it }
        }

        // 2. PATH lookup
        if (!systemPath.isNullOrBlank()) {
            val exeName = makensisFileName(os)
            for (rawEntry in systemPath.split(File.pathSeparatorChar)) {
                val trimmed = rawEntry.trim().trim('"')
                if (trimmed.isEmpty()) continue
                val candidate = File(trimmed).resolve(exeName)
                if (candidate.isFile) return candidate
            }
        }

        // 2b. Standard Windows install locations
        if (os == OS.Windows) {
            for (dir in standardWindowsDirs) {
                findMakensisInPath(dir, os)?.let { return it }
            }
        }

        return null
    }

    /**
     * Full resolution order (1 -> 2 -> 3 managed cache directory).
     */
    fun resolveMakensis(
        explicitToolDir: File? = null,
        gradlePropertyPath: String? = null,
        envNsisPath: String? = null,
        managedNsisDir: File? = null,
        systemPath: String? = System.getenv("PATH"),
        standardWindowsDirs: List<File> = STANDARD_WINDOWS_DIRS.map(::File),
        os: OS = currentOS
    ): File {
        findInstalledMakensis(
            explicitToolDir = explicitToolDir,
            gradlePropertyPath = gradlePropertyPath,
            envNsisPath = envNsisPath,
            systemPath = systemPath,
            standardWindowsDirs = standardWindowsDirs,
            os = os
        )?.let { return it }

        // 3. Managed download cache directory
        findMakensisInPath(managedNsisDir, os)?.let { return it }

        error(
            buildString {
                appendLine("Could not locate NSIS (${makensisFileName(os)}).")
                appendLine("Checked in order:")
                appendLine("  1. Explicit nsisToolDir / -P$NSIS_PATH_PROPERTY / $NSIS_PATH_ENV_VAR")
                appendLine("  2. PATH" + if (os == OS.Windows) " and standard directories (${STANDARD_WINDOWS_DIRS.joinToString(", ")})" else "")
                appendLine("  3. Managed cache: ${managedNsisDir?.absolutePath ?: "<disabled>"}")
                if (os == OS.Windows) {
                    append("Install NSIS 3.x (https://nsis.sourceforge.io) or enable managed download (-P$DOWNLOAD_NSIS_PROPERTY=true).")
                } else {
                    append("Install NSIS via your package manager (e.g., `apt install nsis` or `brew install nsis`) or set -P$NSIS_PATH_PROPERTY.")
                }
            }
        )
    }

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Lazily registers managed NSIS download & unpack tasks on [Project.getRootProject] without
     * failing configuration if `makensis` is not installed yet.
     *
     * Returns the unpack task provider and managed directory when running on Windows and
     * `-Pcompose.desktop.application.downloadNsis` is not `"false"`, or `null` otherwise.
     */
    fun registerManagedDownloadIfEnabled(project: Project): Pair<TaskProvider<UnpackNsisToolsetTask>, File>? {
        if (currentOS != OS.Windows) return null

        val downloadFlag = project.providers.gradleProperty(DOWNLOAD_NSIS_PROPERTY).orNull
        if (downloadFlag.equals("false", ignoreCase = true)) return null

        val root = project.rootProject
        val cacheRoot = project.gradle.gradleUserHomeDir.resolve("compose-jb/nsis-$NSIS_VERSION")
        val zipFile = cacheRoot.resolve("nsis-$NSIS_VERSION.zip")
        val unpackDir = cacheRoot.resolve("unpacked")

        val nsisProp = project.providers.gradleProperty(NSIS_PATH_PROPERTY).orNull
        val nsisEnv = project.providers.environmentVariable(NSIS_PATH_ENV_VAR).orNull

        val downloadTaskProvider: TaskProvider<Download> =
            if (root.tasks.names.contains(DOWNLOAD_NSIS_TASK_NAME)) {
                root.tasks.named(DOWNLOAD_NSIS_TASK_NAME, Download::class.java)
            } else {
                root.tasks.register(DOWNLOAD_NSIS_TASK_NAME, Download::class.java) { dl ->
                    dl.src(NSIS_DOWNLOAD_URL)
                    dl.dest(zipFile)
                    dl.overwrite(false)
                    dl.onlyIf {
                        !zipFile.isFile &&
                            findInstalledMakensis(
                                gradlePropertyPath = nsisProp,
                                envNsisPath = nsisEnv
                            ) == null
                    }
                }
            }

        val unpackTaskProvider: TaskProvider<UnpackNsisToolsetTask> =
            if (root.tasks.names.contains(UNZIP_NSIS_TASK_NAME)) {
                root.tasks.named(UNZIP_NSIS_TASK_NAME, UnpackNsisToolsetTask::class.java)
            } else {
                root.tasks.register(UNZIP_NSIS_TASK_NAME, UnpackNsisToolsetTask::class.java) { unpack ->
                    unpack.dependsOn(downloadTaskProvider)
                    unpack.archiveFile.set(zipFile)
                    unpack.expectedSha256.set(NSIS_ARCHIVE_SHA256)
                    unpack.outputDir.set(unpackDir)
                    unpack.onlyIf {
                        findMakensisInPath(unpackDir) == null &&
                            findInstalledMakensis(
                                gradlePropertyPath = nsisProp,
                                envNsisPath = nsisEnv
                            ) == null
                    }
                }
            }

        return unpackTaskProvider to unpackDir
    }
}

@DisableCachingByDefault(because = "Verifies and unpacks managed NSIS archive into Gradle user cache")
abstract class UnpackNsisToolsetTask : DefaultTask() {
    @get:Inject
    protected abstract val archiveOperations: ArchiveOperations

    @get:Inject
    protected abstract val fileOperations: FileSystemOperations

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val archiveFile: RegularFileProperty

    @get:Input
    abstract val expectedSha256: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun unpack() {
        val dest = outputDir.ioFile
        if (NsisToolset.findMakensisInPath(dest) != null) {
            return
        }
        val zip = archiveFile.ioFile
        check(zip.isFile) { "NSIS archive does not exist: ${zip.absolutePath}" }

        val actualSha = NsisToolset.sha256Hex(zip)
        val expected = expectedSha256.get().trim().lowercase()
        if (expected.isNotEmpty() && actualSha != expected) {
            zip.delete()
            error(
                "SHA-256 verification failed for ${zip.name}:\n" +
                    "  expected: $expected\n" +
                    "  actual:   $actualSha"
            )
        }

        fileOperations.clearDirs(dest)
        fileOperations.copy { spec ->
            spec.duplicatesStrategy = DuplicatesStrategy.INCLUDE
            spec.from(archiveOperations.zipTree(zip))
            spec.into(dest)
        }

        checkNotNull(NsisToolset.findMakensisInPath(dest)) {
            "Unpacked NSIS archive at ${dest.absolutePath} did not contain ${NsisToolset.makensisFileName()}"
        }
    }
}
