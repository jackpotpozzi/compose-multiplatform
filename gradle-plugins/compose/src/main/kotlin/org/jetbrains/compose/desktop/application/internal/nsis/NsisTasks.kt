/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.desktop.application.internal.nsis

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.compose.desktop.application.dsl.FileAssociation
import org.jetbrains.compose.desktop.nsis.NsisCompression
import org.jetbrains.compose.desktop.nsis.NsisUiStyle
import org.jetbrains.compose.desktop.nsis.WindowsInstallMode
import org.jetbrains.compose.internal.utils.OS
import org.jetbrains.compose.internal.utils.clearDirs
import org.jetbrains.compose.internal.utils.currentOS
import org.jetbrains.compose.internal.utils.ioFile
import org.jetbrains.compose.internal.utils.ioFileOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject

/**
 * Generates deterministic NSIS 3.x script (`installer.nsi`), exact install/uninstall file
 * manifests (`install-files.nsh`, `uninstall-files.nsh`), and 24-bit BMP branding assets.
 */
@DisableCachingByDefault(because = "Generates NSIS installer scripts referencing absolute staged app paths")
abstract class GenerateNsisScriptTask : DefaultTask() {
    @get:Inject
    protected abstract val fileOperations: FileSystemOperations

    @get:Input
    abstract val appName: Property<String>

    @get:Input
    abstract val appVersion: Property<String>

    @get:Input
    @get:Optional
    abstract val executableName: Property<String>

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
    abstract val identifier: Property<String>

    @get:Input
    @get:Optional
    abstract val upgradeUuid: Property<String>

    @get:Input
    abstract val installMode: Property<WindowsInstallMode>

    @get:Input
    abstract val installerUi: Property<NsisUiStyle>

    @get:Input
    abstract val dirChooser: Property<Boolean>

    @get:Input
    abstract val desktopShortcut: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val startMenuGroup: Property<String>

    @get:Input
    abstract val autostartOption: Property<Boolean>

    @get:Input
    abstract val launchAfterInstall: Property<Boolean>

    @get:Input
    abstract val compression: Property<NsisCompression>

    @get:Input
    abstract val minWindowsBuild: Property<Int>

    @get:Input
    abstract val languages: ListProperty<String>

    @get:Input
    abstract val urlSchemes: ListProperty<String>

    @get:Input
    abstract val fileAssociations: ListProperty<FileAssociation>

    @get:Input
    abstract val appDataPaths: ListProperty<String>

    @get:Input
    @get:Optional
    abstract val preInstallExitArg: Property<String>

    @get:Input
    @get:Optional
    abstract val preUninstallArg: Property<String>

    @get:Input
    @get:Optional
    abstract val preUninstallRemoveDataArg: Property<String>

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val iconFile: RegularFileProperty

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val headerImageFile: RegularFileProperty

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val sidebarImageFile: RegularFileProperty

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val licenseFile: RegularFileProperty

    @get:Input
    @get:Optional
    abstract val customPreInstallNsi: Property<String>

    @get:Input
    @get:Optional
    abstract val customPostInstallNsi: Property<String>

    @get:Input
    @get:Optional
    abstract val customPreUninstallNsi: Property<String>

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val stagedAppDir: DirectoryProperty

    @get:Internal
    abstract val targetInstallerFile: RegularFileProperty

    @get:OutputDirectory
    abstract val scriptOutputDir: DirectoryProperty

    @get:OutputFile
    abstract val mainScriptFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val outDir = scriptOutputDir.ioFile
        fileOperations.clearDirs(outDir)

        val name = appName.get().trim()
        require(name.isNotEmpty()) { "appName must not be blank" }
        val exe = executableName.orNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (name.endsWith(".exe", ignoreCase = true)) name else "$name.exe"

        val config = NsisInstallerConfig(
            appName = name,
            appVersion = appVersion.get().trim().ifEmpty { "1.0.0" },
            executableName = exe,
            stagedAppDir = stagedAppDir.ioFile,
            outputInstallerFile = targetInstallerFile.ioFile,
            vendor = vendor.orNull.orEmpty(),
            description = appDescription.orNull.orEmpty(),
            copyright = copyright.orNull.orEmpty(),
            identifier = identifier.orNull.orEmpty(),
            upgradeUuid = upgradeUuid.orNull.orEmpty(),
            installMode = installMode.getOrElse(WindowsInstallMode.PER_USER),
            installerUi = installerUi.getOrElse(NsisUiStyle.WIZARD),
            dirChooser = dirChooser.getOrElse(true),
            desktopShortcut = desktopShortcut.getOrElse(true),
            startMenuGroup = startMenuGroup.orNull.orEmpty(),
            autostartOption = autostartOption.getOrElse(false),
            launchAfterInstall = launchAfterInstall.getOrElse(true),
            compression = compression.getOrElse(NsisCompression.LZMA_SOLID),
            minWindowsBuild = minWindowsBuild.getOrElse(19041),
            languages = languages.orNull.orEmpty(),
            urlSchemes = urlSchemes.orNull.orEmpty(),
            fileAssociations = fileAssociations.orNull.orEmpty(),
            appDataPaths = appDataPaths.orNull.orEmpty(),
            preInstallExitArg = preInstallExitArg.orNull ?: "--exit",
            preUninstallArg = preUninstallArg.orNull ?: "--uninstall",
            preUninstallRemoveDataArg = preUninstallRemoveDataArg.orNull ?: "--remove-data",
            iconFile = iconFile.ioFileOrNull,
            headerImageFile = headerImageFile.ioFileOrNull,
            sidebarImageFile = sidebarImageFile.ioFileOrNull,
            licenseFile = licenseFile.ioFileOrNull,
            customPreInstallNsi = customPreInstallNsi.orNull,
            customPostInstallNsi = customPostInstallNsi.orNull,
            customPreUninstallNsi = customPreUninstallNsi.orNull
        )

        val generated = NsisScriptGenerator.writeInstallerArtifacts(config, outDir)
        val expectedMain = mainScriptFile.ioFile
        if (generated.mainScriptFile.canonicalFile != expectedMain.canonicalFile) {
            expectedMain.parentFile?.mkdirs()
            generated.mainScriptFile.copyTo(expectedMain, overwrite = true)
        }
    }
}

/**
 * Compiles a generated NSIS 3.x script into a signed or unsigned Windows Setup `.exe`.
 */
@DisableCachingByDefault(because = "Invokes local/managed makensis toolchain and optional code signing")
abstract class PackageNsisTask : DefaultTask() {
    @get:Inject
    protected abstract val execOperations: ExecOperations

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val scriptDir: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val mainScriptFile: RegularFileProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val stagedAppDir: DirectoryProperty

    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val nsisToolDir: DirectoryProperty

    @get:Internal
    abstract val managedNsisDir: DirectoryProperty

    @get:Input
    @get:Optional
    abstract val nsisPathProperty: Property<String>

    @get:Input
    @get:Optional
    abstract val nsisPathEnv: Property<String>

    @get:Input
    abstract val signingEnabled: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val signCommand: Property<String>

    @get:Input
    abstract val uninstallerSigningWorkaround: Property<Boolean>

    @get:OutputFile
    abstract val outputInstallerFile: RegularFileProperty

    @TaskAction
    fun packageInstaller() {
        val makensis = NsisToolset.resolveMakensis(
            explicitToolDir = nsisToolDir.ioFileOrNull,
            gradlePropertyPath = nsisPathProperty.orNull,
            envNsisPath = nsisPathEnv.orNull,
            managedNsisDir = managedNsisDir.ioFileOrNull
        )
        val scriptFile = mainScriptFile.ioFile
        val outInstaller = outputInstallerFile.ioFile
        outInstaller.parentFile?.mkdirs()

        val opt = if (currentOS == OS.Windows) "/" else "-"
        val shouldSign = signingEnabled.getOrElse(false)
        val signCmd = signCommand.orNull?.trim().orEmpty()
        if (shouldSign) {
            require(signCmd.isNotEmpty()) {
                "signing.enabled is true but signing.signCommand is blank"
            }
        }

        val twoPass = shouldSign && uninstallerSigningWorkaround.getOrElse(true) && currentOS == OS.Windows
        if (twoPass) {
            val signingWorkDir = scriptDir.ioFile.resolve("signing").apply { mkdirs() }
            val extractorExe = signingWorkDir.resolve("extract-uninstaller.exe")
            val signedUninstaller = signingWorkDir.resolve("Uninstall.exe")
            extractorExe.delete()
            signedUninstaller.delete()

            // Pass 1: build temporary uninstaller extractor
            runMakensis(
                makensis = makensis,
                workingDir = scriptDir.ioFile,
                args = listOf(
                    "${opt}V3",
                    "${opt}DEXTRACT_UNINSTALLER_ONLY",
                    "${opt}DUNINSTALLER_EXTRACTOR_OUT=${extractorExe.absolutePath}",
                    "${opt}DUNINSTALLER_TARGET=${signedUninstaller.absolutePath}",
                    scriptFile.absolutePath
                )
            )
            check(extractorExe.isFile) { "NSIS uninstaller extractor was not created: ${extractorExe.absolutePath}" }

            // Run extractor to emit Uninstall.exe
            val extractResult = execOperations.exec { spec ->
                spec.executable = extractorExe.absolutePath
                spec.workingDir = signingWorkDir
                spec.isIgnoreExitValue = true
            }
            check(extractResult.exitValue == 0 && signedUninstaller.isFile) {
                "Failed to extract Uninstall.exe (exit=${extractResult.exitValue})"
            }

            // Sign Uninstall.exe
            runSignCommand(signCmd, signedUninstaller)

            // Pass 2: compile full setup embedding signed Uninstall.exe
            runMakensis(
                makensis = makensis,
                workingDir = scriptDir.ioFile,
                args = listOf(
                    "${opt}V3",
                    "${opt}DPREBUILT_UNINSTALLER=${signedUninstaller.absolutePath}",
                    "${opt}DOUTPUT=${outInstaller.absolutePath}",
                    scriptFile.absolutePath
                )
            )
        } else {
            runMakensis(
                makensis = makensis,
                workingDir = scriptDir.ioFile,
                args = listOf(
                    "${opt}V3",
                    "${opt}DOUTPUT=${outInstaller.absolutePath}",
                    scriptFile.absolutePath
                )
            )
        }

        check(outInstaller.isFile) {
            "NSIS compiler succeeded but installer file was not found: ${outInstaller.absolutePath}"
        }

        if (shouldSign) {
            runSignCommand(signCmd, outInstaller)
        }

        logger.lifecycle("The NSIS installer is written to ${outInstaller.canonicalPath}")
    }

    private fun runMakensis(makensis: File, workingDir: File, args: List<String>) {
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val result = execOperations.exec { spec ->
            spec.executable = makensis.absolutePath
            spec.workingDir = workingDir
            spec.args(args)
            spec.standardOutput = stdout
            spec.errorOutput = stderr
            spec.isIgnoreExitValue = true
        }
        val outText = stdout.toString(Charsets.UTF_8.name())
        val errText = stderr.toString(Charsets.UTF_8.name())
        if (result.exitValue != 0) {
            error(
                buildString {
                    appendLine("makensis failed with exit code ${result.exitValue}")
                    appendLine("Command: ${makensis.absolutePath} ${args.joinToString(" ")}")
                    if (outText.isNotBlank()) {
                        appendLine("--- stdout ---")
                        appendLine(outText.trim())
                    }
                    if (errText.isNotBlank()) {
                        appendLine("--- stderr ---")
                        appendLine(errText.trim())
                    }
                }
            )
        }
        if (logger.isInfoEnabled && outText.isNotBlank()) {
            logger.info(outText)
        }
    }

    private fun runSignCommand(commandTemplate: String, targetFile: File) {
        val tokens = splitCommandLine(commandTemplate)
        require(tokens.isNotEmpty()) { "signing.signCommand must not be empty" }
        val hasPlaceholder = tokens.any { it.contains("{file}") }
        val resolved = tokens.map { it.replace("{file}", targetFile.absolutePath) } +
            if (hasPlaceholder) emptyList() else listOf(targetFile.absolutePath)

        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val result = execOperations.exec { spec ->
            spec.executable = resolved.first()
            spec.args(resolved.drop(1))
            spec.standardOutput = stdout
            spec.errorOutput = stderr
            spec.isIgnoreExitValue = true
        }
        if (result.exitValue != 0) {
            error(
                "Signing command failed (exit=${result.exitValue}) for ${targetFile.absolutePath}:\n" +
                    stdout.toString(Charsets.UTF_8.name()) + "\n" +
                    stderr.toString(Charsets.UTF_8.name())
            )
        }
    }

    internal companion object {
        fun splitCommandLine(command: String): List<String> {
            val result = mutableListOf<String>()
            val current = StringBuilder()
            var inSingle = false
            var inDouble = false
            var i = 0
            while (i < command.length) {
                val ch = command[i]
                when {
                    ch == '\'' && !inDouble -> inSingle = !inSingle
                    ch == '"' && !inSingle -> inDouble = !inDouble
                    ch.isWhitespace() && !inSingle && !inDouble -> {
                        if (current.isNotEmpty()) {
                            result.add(current.toString())
                            current.setLength(0)
                        }
                    }
                    else -> current.append(ch)
                }
                i++
            }
            if (current.isNotEmpty()) {
                result.add(current.toString())
            }
            return result
        }
    }
}
