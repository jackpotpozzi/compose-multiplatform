/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.desktop

import org.gradle.api.Action
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.ProjectLayout
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.bundling.Compression
import org.gradle.api.tasks.bundling.Tar
import org.gradle.api.tasks.bundling.Zip
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.compose.desktop.application.internal.appimage.AppImageToolset
import org.jetbrains.compose.desktop.application.internal.appimage.PackageNativeLinuxAppImageTask
import org.jetbrains.compose.desktop.application.internal.nsis.CompileNativeWindowsResourcesTask
import org.jetbrains.compose.desktop.application.internal.nsis.GenerateNsisScriptTask
import org.jetbrains.compose.desktop.application.internal.nsis.NsisToolset
import org.jetbrains.compose.desktop.application.internal.nsis.PackageNsisTask
import org.jetbrains.compose.desktop.application.internal.nsis.WindowsPeResources
import org.jetbrains.compose.desktop.nsis.NativeDesktopLinuxSettings
import org.jetbrains.compose.desktop.nsis.NativeDesktopWindowsSettings
import org.jetbrains.compose.internal.KOTLIN_MPP_PLUGIN_ID
import org.jetbrains.compose.internal.utils.OS
import org.jetbrains.compose.internal.utils.clearDirs
import org.jetbrains.compose.internal.utils.currentOS
import org.jetbrains.compose.internal.utils.ioFile
import org.jetbrains.compose.internal.utils.ioFileOrNull
import org.jetbrains.compose.internal.utils.uppercaseFirstChar
import org.jetbrains.compose.resources.NATIVE_DESKTOP_COMPOSE_RESOURCES_ROOT_DIR
import org.jetbrains.compose.resources.NATIVE_DESKTOP_FAMILIES
import org.jetbrains.compose.resources.copyComposeResourcesNativeTaskName
import org.jetbrains.compose.resources.stageSkikoNativeRuntimeTaskName
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.Executable
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.konan.target.Family
import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject

internal const val NATIVE_DESKTOP_TASK_GROUP = "compose desktop (native)"
internal const val NATIVE_DESKTOP_DEFAULT_DIST_DIR = "compose/native-dist"

/**
 * DSL extension configured via `compose.nativeDesktop { ... }` for packaging
 * Kotlin/Native desktop executables (`mingwX64` and `linuxX64`) into portable
 * bundles and distributable archives.
 */
abstract class NativeDesktopExtension @Inject constructor(
    objects: ObjectFactory,
    layout: ProjectLayout,
    project: Project
) {
    /**
     * Application name used for output directories, executable name, `.desktop` entry, and archives.
     * Defaults to the Gradle project name.
     */
    val appName: Property<String> = objects.property(String::class.java).convention(project.name)

    /**
     * Application version string used for distribution metadata and archive names.
     * Defaults to the Gradle project version if specified, otherwise `"1.0.0"`.
     */
    val appVersion: Property<String> = objects.property(String::class.java).convention(
        project.provider {
            project.version.toString().takeIf { it.isNotBlank() && it != "unspecified" } ?: "1.0.0"
        }
    )

    /**
     * Base output directory for native desktop distributions.
     * Defaults to `build/compose/native-dist`.
     */
    val outputDir: DirectoryProperty = objects.directoryProperty().convention(
        layout.buildDirectory.dir(NATIVE_DESKTOP_DEFAULT_DIST_DIR)
    )

    /**
     * Optional Windows application icon (`.ico`).
     */
    val iconWindows: RegularFileProperty = objects.fileProperty()

    /**
     * Optional Linux application icon (`.png`).
     */
    val iconLinux: RegularFileProperty = objects.fileProperty()

    /**
     * Custom URL schemes handled by the application (e.g., `listOf("beaton")`).
     * On Linux, emits `MimeType=x-scheme-handler/<scheme>;` in `<appName>.desktop`.
     * On Windows, emits portable URL-scheme registration metadata alongside the bundle.
     */
    val urlSchemes: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /**
     * Extra Windows native libraries, directories, or resource files (e.g., `libvlc`, `cef`, extra DLLs)
     * to stage beside the executable in the Windows portable bundle.
     */
    val extraNativeResourcesWindows: ConfigurableFileCollection = objects.fileCollection()

    /**
     * Extra Linux native libraries, directories, or resource files (e.g., `libvlc`, `cef`, extra `.so` libs)
     * to stage into `usr/lib/` of the Linux AppDir.
     */
    val extraNativeResourcesLinux: ConfigurableFileCollection = objects.fileCollection()

    /**
     * Freedesktop.org `.desktop` Categories (e.g., `listOf("AudioVideo", "Audio")`).
     * Defaults to `listOf("Utility")`.
     */
    val desktopCategories: ListProperty<String> = objects.listProperty(String::class.java)
        .convention(listOf("Utility"))

    /**
     * Optional application description used as `Comment=` in Linux `.desktop` and Windows metadata.
     */
    val description: Property<String> = objects.property(String::class.java)

    /**
     * Application vendor/publisher name used in Windows PE VersionInfo and Add/Remove Programs.
     * Falls back to [appName] when blank.
     */
    val vendor: Property<String> = objects.property(String::class.java).convention("")

    /**
     * Optional legal copyright notice embedded in Windows PE resources and NSIS installer metadata.
     */
    val copyright: Property<String> = objects.property(String::class.java)

    /**
     * Optional reverse-DNS application identifier (e.g., `"com.monogon.beaton.desktop"`), used as
     * Windows `System.AppUserModel.ID` on Start Menu shortcuts and ProgID prefix.
     */
    val identifier: Property<String> = objects.property(String::class.java)

    /**
     * Windows-specific NSIS installer and PE resource settings.
     */
    @get:Nested
    val windows: NativeDesktopWindowsSettings = objects.newInstance(NativeDesktopWindowsSettings::class.java)

    /**
     * Linux-specific Type-2 AppImage packaging settings.
     */
    @get:Nested
    val linux: NativeDesktopLinuxSettings = objects.newInstance(NativeDesktopLinuxSettings::class.java)

    fun windows(action: Action<in NativeDesktopWindowsSettings>) {
        action.execute(windows)
    }

    fun linux(action: Action<in NativeDesktopLinuxSettings>) {
        action.execute(linux)
    }
}

internal fun Project.configureNativeDesktopPackaging(extension: NativeDesktopExtension) {
    plugins.withId(KOTLIN_MPP_PLUGIN_ID) {
        val kotlinExtension = extensions.getByType(KotlinMultiplatformExtension::class.java)
        kotlinExtension.targets.withType(KotlinNativeTarget::class.java).all { nativeTarget ->
            val family = nativeTarget.konanTarget.family
            if (family !in NATIVE_DESKTOP_FAMILIES) return@all

            nativeTarget.binaries.withType(Executable::class.java).all { binary ->
                when (family) {
                    Family.MINGW -> configureWindowsNativePackaging(extension, nativeTarget, binary)
                    Family.LINUX -> configureLinuxNativePackaging(extension, nativeTarget, binary)
                    else -> Unit
                }
            }
        }
    }
}

private fun Project.onAfterEvaluate(action: () -> Unit) {
    if (state.executed) {
        action()
    } else {
        afterEvaluate { action() }
    }
}

private data class NativePackagingTaskSuffix(
    val prefixPart: String,
    val buildTypeCap: String,
    val targetPart: String
) {
    val variantSuffix: String get() = "$prefixPart$buildTypeCap$targetPart"
}

private fun Project.resolvePackagingTaskSuffix(
    binary: Executable,
    nativeTarget: KotlinNativeTarget,
    platformSuffix: String,
    archiveVerb: String
): NativePackagingTaskSuffix {
    val buildTypeLower = binary.buildType.name.lowercase()
    val buildTypeCap = buildTypeLower.uppercaseFirstChar()
    val defaultBinaryName = "${buildTypeLower}Executable"
    val prefixPart = if (binary.name == defaultBinaryName) {
        ""
    } else {
        binary.name.removeSuffix("${buildTypeCap}Executable").uppercaseFirstChar()
    }
    val candidatePackage = "packageNative$prefixPart$buildTypeCap$platformSuffix"
    val candidateArchive = "packageNative$archiveVerb$prefixPart$buildTypeCap$platformSuffix"
    val targetPart = if (candidatePackage !in tasks.names && candidateArchive !in tasks.names) {
        ""
    } else {
        nativeTarget.targetName.uppercaseFirstChar()
    }
    return NativePackagingTaskSuffix(prefixPart, buildTypeCap, targetPart)
}

private fun Project.configureWindowsNativePackaging(
    extension: NativeDesktopExtension,
    nativeTarget: KotlinNativeTarget,
    binary: Executable
) {
    val buildTypeLower = binary.buildType.name.lowercase()
    val suffix = resolvePackagingTaskSuffix(
        binary = binary,
        nativeTarget = nativeTarget,
        platformSuffix = "Windows",
        archiveVerb = "Zip"
    )
    val variant = suffix.variantSuffix
    val packageTaskName = "packageNative${variant}Windows"
    val zipTaskName = "packageNativeZip${variant}Windows"
    val peResourcesTaskName = "compileNativeWindowsResources$variant"
    val generateNsisTaskName = "generateNativeNsisScript${variant}Windows"
    val packageNsisTaskName = "packageNativeNsis${variant}Windows"

    // 1. Windows PE Resource & Manifest compiler (app.manifest, VS_VERSION_INFO, .ico)
    val peWorkDir = layout.buildDirectory.dir("compose/tmp/win-resources/$peResourcesTaskName-src")
    val peCompiledFile = layout.buildDirectory.file("compose/tmp/win-resources/$peResourcesTaskName-out/app-resources.res")
    val peResourcesTask = tasks.register(peResourcesTaskName, CompileNativeWindowsResourcesTask::class.java) { task ->
        task.group = NATIVE_DESKTOP_TASK_GROUP
        task.description = "Compiles Windows PE resources (manifest, version info, icon) for the $buildTypeLower binary."
        task.appName.set(extension.appName)
        task.appVersion.set(extension.appVersion)
        task.vendor.set(extension.vendor)
        task.appDescription.set(extension.description)
        task.copyright.set(extension.copyright)
        task.originalFilename.set(extension.appName.map { app ->
            val trimmed = app.trim()
            if (trimmed.endsWith(".exe", ignoreCase = true)) trimmed else "$trimmed.exe"
        })
        task.iconFile.set(extension.iconWindows)
        task.konanDataDirEnv.set(providers.environmentVariable("KONAN_DATA_DIR"))
        task.outputDir.set(peWorkDir)
        task.compiledResourceFile.set(peCompiledFile)
    }

    onAfterEvaluate {
        val konanDir = providers.environmentVariable("KONAN_DATA_DIR").orNull
        val canCompileWinPe = currentOS == OS.Windows || WindowsPeResources.findWindres(konanDataDir = konanDir) != null
        if (extension.windows.embedPeResources.getOrElse(true) && canCompileWinPe) {
            val resPath = peCompiledFile.get().asFile.absolutePath
            binary.linkerOpts(resPath)
            binary.linkTaskProvider.configure { linkTask ->
                linkTask.dependsOn(peResourcesTask)
                linkTask.inputs.file(peResourcesTask.flatMap { it.compiledResourceFile })
                    .withPathSensitivity(PathSensitivity.NAME_ONLY)
            }
        }
    }

    val copyResourcesTaskName = copyComposeResourcesNativeTaskName(nativeTarget.targetName, binary.name)
    val stageSkikoTaskName = stageSkikoNativeRuntimeTaskName(nativeTarget.targetName, binary.name)

    val binaryOutDir = binary.outputDirectory
    val stagedResourcesDir = binaryOutDir.resolve(NATIVE_DESKTOP_COMPOSE_RESOURCES_ROOT_DIR)

    val packageTask = tasks.register(packageTaskName, PackageNativeWindowsTask::class.java) { task ->
        task.group = NATIVE_DESKTOP_TASK_GROUP
        task.description = "Packages the Windows native desktop $buildTypeLower portable application image."

        task.dependsOn(binary.linkTaskProvider)
        task.dependsOn(tasks.matching { it.name == copyResourcesTaskName || it.name == stageSkikoTaskName })

        task.appName.set(extension.appName)
        task.appVersion.set(extension.appVersion)
        task.executable.set(layout.file(binary.linkTaskProvider.map { it.binary.outputFile }))
        task.binaryOutputDirectory.set(binaryOutDir)
        task.stagedRuntimeFiles.from(
            objects.fileTree().from(binaryOutDir).apply {
                include("*.dll", "*.DLL", "icudtl.dat")
            }
        )
        task.stagedComposeResourcesDirectory.set(stagedResourcesDir)
        task.stagedComposeResourcesFiles.from(objects.fileTree().from(stagedResourcesDir))
        task.extraNativeResources.from(extension.extraNativeResourcesWindows)
        task.iconFile.set(extension.iconWindows)
        task.urlSchemes.set(extension.urlSchemes)
        task.appDescription.set(extension.description)
        task.destinationDir.set(
            extension.outputDir.dir(extension.appName.map { app -> "windows-$buildTypeLower/$app" })
        )
    }

    tasks.register(zipTaskName, Zip::class.java) { zipTask ->
        zipTask.group = NATIVE_DESKTOP_TASK_GROUP
        zipTask.description = "Creates a distributable ZIP archive of the Windows native desktop $buildTypeLower application."
        zipTask.dependsOn(packageTask)
        zipTask.destinationDirectory.set(extension.outputDir.dir("windows-$buildTypeLower"))
        zipTask.archiveBaseName.set(extension.appName)
        zipTask.archiveVersion.set(extension.appVersion)
        zipTask.archiveClassifier.set(
            if (buildTypeLower == "release") "windows-x64" else "windows-x64-$buildTypeLower"
        )
        zipTask.isReproducibleFileOrder = true
        zipTask.isPreserveFileTimestamps = false
        zipTask.from(packageTask.flatMap { it.destinationDir }) { spec ->
            spec.into(extension.appName)
        }
    }

    // 2. NSIS 3.x script generator & setup .exe packager
    val nsisFileNameProvider = extension.appName.zip(extension.appVersion) { app, ver ->
        val cleanName = app.trim()
        val cleanVer = ver.trim().ifEmpty { "1.0.0" }
        if (buildTypeLower == "release") {
            "$cleanName-$cleanVer-Setup-x64.exe"
        } else {
            "$cleanName-$cleanVer-$buildTypeLower-Setup-x64.exe"
        }
    }
    val installerFileProvider = extension.outputDir
        .dir("windows-$buildTypeLower")
        .zip(nsisFileNameProvider) { dir, fileName -> dir.file(fileName) }
    val nsisScriptDirProvider = layout.buildDirectory.dir("compose/tmp/nsis/$generateNsisTaskName")

    val generateNsisTask = tasks.register(generateNsisTaskName, GenerateNsisScriptTask::class.java) { task ->
        task.group = NATIVE_DESKTOP_TASK_GROUP
        task.description = "Generates NSIS 3.x installer scripts and manifests for the Windows native desktop $buildTypeLower build."
        task.dependsOn(packageTask)

        task.appName.set(extension.appName)
        task.appVersion.set(extension.appVersion)
        task.executableName.set(extension.appName.map { app ->
            val trimmed = app.trim()
            if (trimmed.endsWith(".exe", ignoreCase = true)) trimmed else "$trimmed.exe"
        })
        task.vendor.set(extension.vendor)
        task.appDescription.set(extension.description)
        task.copyright.set(extension.copyright)
        task.identifier.set(extension.identifier)
        task.upgradeUuid.set(extension.windows.upgradeUuid)
        task.installMode.set(extension.windows.installMode)
        task.installerUi.set(extension.windows.installerUi)
        task.dirChooser.set(extension.windows.dirChooser)
        task.desktopShortcut.set(extension.windows.desktopShortcut)
        task.startMenuGroup.set(extension.windows.startMenuGroup)
        task.autostartOption.set(extension.windows.autostartOption)
        task.launchAfterInstall.set(extension.windows.launchAfterInstall)
        task.compression.set(extension.windows.compression)
        task.minWindowsBuild.set(extension.windows.minWindowsBuild)
        task.languages.set(extension.windows.languages)
        task.urlSchemes.set(extension.urlSchemes)
        task.fileAssociations.set(extension.windows.fileAssociations)
        task.appDataPaths.set(extension.windows.appDataPaths)
        task.preInstallExitArg.set(extension.windows.preInstallExitArg)
        task.preUninstallArg.set(extension.windows.preUninstallArg)
        task.preUninstallRemoveDataArg.set(extension.windows.preUninstallRemoveDataArg)
        task.iconFile.set(extension.iconWindows)
        task.headerImageFile.set(extension.windows.branding.headerImage)
        task.sidebarImageFile.set(extension.windows.branding.sidebarImage)
        task.licenseFile.set(extension.windows.branding.licenseFile)
        task.customPreInstallNsi.set(extension.windows.customPreInstallNsi)
        task.customPostInstallNsi.set(extension.windows.customPostInstallNsi)
        task.customPreUninstallNsi.set(extension.windows.customPreUninstallNsi)
        task.stagedAppDir.set(packageTask.flatMap { it.destinationDir })
        task.targetInstallerFile.set(installerFileProvider)
        task.scriptOutputDir.set(nsisScriptDirProvider)
        task.mainScriptFile.set(nsisScriptDirProvider.map { it.file("installer.nsi") })
    }

    val packageNsisTask = tasks.register(packageNsisTaskName, PackageNsisTask::class.java) { task ->
        task.group = NATIVE_DESKTOP_TASK_GROUP
        task.description = "Builds a Windows NSIS 3.x Setup installer (.exe) for the native desktop $buildTypeLower build."
        task.dependsOn(generateNsisTask, packageTask)

        task.scriptDir.set(generateNsisTask.flatMap { it.scriptOutputDir })
        task.mainScriptFile.set(generateNsisTask.flatMap { it.mainScriptFile })
        task.stagedAppDir.set(packageTask.flatMap { it.destinationDir })
        task.nsisToolDir.set(extension.windows.nsisToolDir)
        task.nsisPathProperty.set(providers.gradleProperty(NsisToolset.NSIS_PATH_PROPERTY))
        task.nsisPathEnv.set(providers.environmentVariable(NsisToolset.NSIS_PATH_ENV_VAR))
        task.signingEnabled.set(extension.windows.signing.enabled)
        task.signCommand.set(extension.windows.signing.signCommand)
        task.uninstallerSigningWorkaround.set(extension.windows.signing.uninstallerWorkaround)
        task.outputInstallerFile.set(installerFileProvider)
    }

    onAfterEvaluate {
        val managedNsis = NsisToolset.registerManagedDownloadIfEnabled(this)
        if (managedNsis != null) {
            packageNsisTask.configure { task ->
                task.managedNsisDir.set(managedNsis.second)
                if (!extension.windows.nsisToolDir.isPresent) {
                    task.dependsOn(managedNsis.first)
                }
            }
        }
    }
}

private fun Project.configureLinuxNativePackaging(
    extension: NativeDesktopExtension,
    nativeTarget: KotlinNativeTarget,
    binary: Executable
) {
    val buildTypeLower = binary.buildType.name.lowercase()
    val suffix = resolvePackagingTaskSuffix(
        binary = binary,
        nativeTarget = nativeTarget,
        platformSuffix = "Linux",
        archiveVerb = "Tar"
    )
    val variant = suffix.variantSuffix
    val packageTaskName = "packageNative${variant}Linux"
    val tarTaskName = "packageNativeTar${variant}Linux"
    val appImageTaskName = "packageNativeAppImage${variant}Linux"

    val copyResourcesTaskName = copyComposeResourcesNativeTaskName(nativeTarget.targetName, binary.name)

    val binaryOutDir = binary.outputDirectory
    val stagedResourcesDir = binaryOutDir.resolve(NATIVE_DESKTOP_COMPOSE_RESOURCES_ROOT_DIR)

    val packageTask = tasks.register(packageTaskName, PackageNativeLinuxAppDirTask::class.java) { task ->
        task.group = NATIVE_DESKTOP_TASK_GROUP
        task.description = "Packages the Linux native desktop $buildTypeLower portable AppDir."

        task.dependsOn(binary.linkTaskProvider)
        task.dependsOn(tasks.matching { it.name == copyResourcesTaskName })

        task.appName.set(extension.appName)
        task.appVersion.set(extension.appVersion)
        task.executable.set(layout.file(binary.linkTaskProvider.map { it.binary.outputFile }))
        task.binaryOutputDirectory.set(binaryOutDir)
        task.stagedRuntimeFiles.from(
            objects.fileTree().from(binaryOutDir).apply {
                include("*.so", "*.so.*")
            }
        )
        task.stagedComposeResourcesDirectory.set(stagedResourcesDir)
        task.stagedComposeResourcesFiles.from(objects.fileTree().from(stagedResourcesDir))
        task.extraNativeResources.from(extension.extraNativeResourcesLinux)
        task.iconFile.set(extension.iconLinux)
        task.urlSchemes.set(extension.urlSchemes)
        task.desktopCategories.set(extension.desktopCategories)
        task.appDescription.set(extension.description)
        task.destinationDir.set(
            extension.outputDir.dir(extension.appName.map { app -> "linux-$buildTypeLower/$app.AppDir" })
        )
    }

    tasks.register(tarTaskName, Tar::class.java) { tarTask ->
        tarTask.group = NATIVE_DESKTOP_TASK_GROUP
        tarTask.description = "Creates a distributable tar.gz archive of the Linux native desktop $buildTypeLower AppDir."
        tarTask.dependsOn(packageTask)
        tarTask.compression = Compression.GZIP
        tarTask.archiveExtension.set("tar.gz")
        tarTask.destinationDirectory.set(extension.outputDir.dir("linux-$buildTypeLower"))
        tarTask.archiveBaseName.set(extension.appName)
        tarTask.archiveVersion.set(extension.appVersion)
        tarTask.archiveClassifier.set(
            if (buildTypeLower == "release") "linux-x64" else "linux-x64-$buildTypeLower"
        )
        tarTask.isReproducibleFileOrder = true
        tarTask.isPreserveFileTimestamps = false
        tarTask.from(packageTask.flatMap { it.destinationDir }) { spec ->
            spec.into(extension.appName.map { app -> "$app.AppDir" })
            spec.filesMatching("AppRun") { details ->
                details.permissions { perms -> perms.unix("0755") }
            }
            spec.filesMatching("usr/bin/*") { details ->
                if (!details.isDirectory) {
                    details.permissions { perms -> perms.unix("0755") }
                }
            }
        }
    }

    val appImageFileNameProvider = extension.appName.zip(extension.appVersion) { app, ver ->
        val cleanName = app.trim()
        val cleanVer = ver.trim().ifEmpty { "1.0.0" }
        if (buildTypeLower == "release") {
            "$cleanName-$cleanVer-x86_64.AppImage"
        } else {
            "$cleanName-$cleanVer-$buildTypeLower-x86_64.AppImage"
        }
    }
    val appImageFileProvider = extension.outputDir
        .dir("linux-$buildTypeLower")
        .zip(appImageFileNameProvider) { dir, fileName -> dir.file(fileName) }

    val appImageTask = tasks.register(appImageTaskName, PackageNativeLinuxAppImageTask::class.java) { task ->
        task.group = NATIVE_DESKTOP_TASK_GROUP
        task.description = "Creates a Type-2 Linux AppImage for the native desktop $buildTypeLower build."
        task.dependsOn(packageTask)

        task.appDir.set(packageTask.flatMap { it.destinationDir })
        task.appImageEnabled.set(extension.linux.appImageEnabled)
        task.compression.set(extension.linux.appImageCompression)
        task.updateInfo.set(extension.linux.appImageUpdateInfo)
        task.appImageToolPath.set(extension.linux.appImageToolPath)
        task.appImageRuntimePath.set(extension.linux.appImageRuntimePath)
        task.appImageToolProperty.set(providers.gradleProperty(AppImageToolset.APPIMAGE_TOOL_PROPERTY))
        task.appImageRuntimeProperty.set(providers.gradleProperty(AppImageToolset.APPIMAGE_RUNTIME_PROPERTY))
        task.outputAppImage.set(appImageFileProvider)
        task.onlyIf { (it as PackageNativeLinuxAppImageTask).appImageEnabled.getOrElse(true) }
    }

    onAfterEvaluate {
        val managedRuntime = AppImageToolset.registerManagedRuntimeDownloadIfEnabled(this)
        if (managedRuntime != null) {
            appImageTask.configure { task ->
                task.managedRuntimeFile.set(managedRuntime.second)
                if (extension.linux.appImageEnabled.getOrElse(true) &&
                    !extension.linux.appImageToolPath.isPresent &&
                    !extension.linux.appImageRuntimePath.isPresent
                ) {
                    task.dependsOn(managedRuntime.first)
                }
            }
        }
    }
}

@DisableCachingByDefault(because = "Assembles Windows portable native desktop bundle")
abstract class PackageNativeWindowsTask : DefaultTask() {
    @get:Inject
    protected abstract val fileOperations: FileSystemOperations

    @get:Input
    abstract val appName: Property<String>

    @get:Input
    abstract val appVersion: Property<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val executable: RegularFileProperty

    @get:Internal
    abstract val binaryOutputDirectory: DirectoryProperty

    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val stagedRuntimeFiles: ConfigurableFileCollection

    @get:Internal
    abstract val stagedComposeResourcesDirectory: DirectoryProperty

    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val stagedComposeResourcesFiles: ConfigurableFileCollection

    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val extraNativeResources: ConfigurableFileCollection

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val iconFile: RegularFileProperty

    @get:Input
    abstract val urlSchemes: ListProperty<String>

    @get:Input
    @get:Optional
    abstract val appDescription: Property<String>

    @get:OutputDirectory
    abstract val destinationDir: DirectoryProperty

    @TaskAction
    fun packageWindows() {
        val bundleDir = destinationDir.ioFile
        fileOperations.clearDirs(bundleDir)

        val name = appName.get().trim()
        require(name.isNotEmpty()) { "compose.nativeDesktop.appName must not be blank" }
        val version = appVersion.get().trim().ifEmpty { "1.0.0" }
        val exeName = if (name.endsWith(".exe", ignoreCase = true)) name else "$name.exe"

        // 1. Stage runtime files next to the linked binary (skiko-native-windows-x64.dll, icudtl.dat, etc.)
        val binDir = binaryOutputDirectory.ioFileOrNull ?: executable.ioFile.parentFile
        binDir?.listFiles()
            ?.filter { it.isFile && isWindowsRuntimeFile(it.name) }
            ?.forEach { runtimeFile ->
                runtimeFile.copyTo(bundleDir.resolve(runtimeFile.name), overwrite = true)
            }

        // 2. Stage Compose resources
        val resourcesSrc = stagedComposeResourcesDirectory.ioFileOrNull
            ?: binDir?.resolve(NATIVE_DESKTOP_COMPOSE_RESOURCES_ROOT_DIR)
        if (resourcesSrc != null && resourcesSrc.isDirectory) {
            val targetResourcesDir = bundleDir.resolve(NATIVE_DESKTOP_COMPOSE_RESOURCES_ROOT_DIR)
            targetResourcesDir.mkdirs()
            fileOperations.copy { copySpec ->
                copySpec.duplicatesStrategy = DuplicatesStrategy.INCLUDE
                copySpec.from(resourcesSrc)
                copySpec.into(targetResourcesDir)
            }
        }

        // 3. Stage extra Windows native resources (libvlc, cef, extra DLLs/dirs)
        if (!extraNativeResources.isEmpty) {
            fileOperations.copy { copySpec ->
                copySpec.duplicatesStrategy = DuplicatesStrategy.INCLUDE
                copySpec.from(extraNativeResources)
                copySpec.into(bundleDir)
            }
        }

        // 4. Copy the compiled executable as <appName>.exe
        executable.ioFile.copyTo(bundleDir.resolve(exeName), overwrite = true)

        // 5. Optional Windows icon (.ico)
        val iconSrc = iconFile.ioFileOrNull?.takeIf { it.isFile }
        val stagedIconName = if (iconSrc != null) {
            val ext = iconSrc.extension.ifEmpty { "ico" }
            val targetIconName = "$name.$ext"
            iconSrc.copyTo(bundleDir.resolve(targetIconName), overwrite = true)
            targetIconName
        } else {
            null
        }

        // 6. Optional URL-scheme metadata and portable HKCU registration script
        val schemes = normalizeUrlSchemes(urlSchemes.orNull.orEmpty())
        if (schemes.isNotEmpty()) {
            bundleDir.resolve("url-schemes.properties").writeText(
                generateWindowsUrlSchemesMetadata(
                    appName = name,
                    appVersion = version,
                    executableName = exeName,
                    iconFileName = stagedIconName,
                    description = appDescription.orNull,
                    urlSchemes = schemes
                ),
                Charsets.UTF_8
            )
            bundleDir.resolve("register-url-schemes.ps1").writeText(
                generateWindowsUrlSchemeRegistrationScript(
                    appName = name,
                    executableName = exeName,
                    iconFileName = stagedIconName,
                    urlSchemes = schemes
                ),
                Charsets.UTF_8
            )
        }
    }
}

@DisableCachingByDefault(because = "Assembles Linux portable native desktop AppDir")
abstract class PackageNativeLinuxAppDirTask : DefaultTask() {
    @get:Inject
    protected abstract val fileOperations: FileSystemOperations

    @get:Inject
    protected abstract val execOperations: ExecOperations

    @get:Input
    abstract val appName: Property<String>

    @get:Input
    abstract val appVersion: Property<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val executable: RegularFileProperty

    @get:Internal
    abstract val binaryOutputDirectory: DirectoryProperty

    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val stagedRuntimeFiles: ConfigurableFileCollection

    @get:Internal
    abstract val stagedComposeResourcesDirectory: DirectoryProperty

    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val stagedComposeResourcesFiles: ConfigurableFileCollection

    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val extraNativeResources: ConfigurableFileCollection

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val iconFile: RegularFileProperty

    @get:Input
    abstract val urlSchemes: ListProperty<String>

    @get:Input
    abstract val desktopCategories: ListProperty<String>

    @get:Input
    @get:Optional
    abstract val appDescription: Property<String>

    @get:OutputDirectory
    abstract val destinationDir: DirectoryProperty

    @TaskAction
    fun packageLinux() {
        val appDir = destinationDir.ioFile
        fileOperations.clearDirs(appDir)

        val name = appName.get().trim()
        require(name.isNotEmpty()) { "compose.nativeDesktop.appName must not be blank" }
        val version = appVersion.get().trim().ifEmpty { "1.0.0" }

        val usrBinDir = appDir.resolve("usr/bin").apply { mkdirs() }
        val usrLibDir = appDir.resolve("usr/lib").apply { mkdirs() }

        // 1. Copy compiled binary to usr/bin/<appName>
        val targetExe = usrBinDir.resolve(name)
        executable.ioFile.copyTo(targetExe, overwrite = true)
        targetExe.setExecutable(true, false)

        // 2. Stage Compose resources into usr/bin/compose-resources/
        val binDir = binaryOutputDirectory.ioFileOrNull ?: executable.ioFile.parentFile
        val resourcesSrc = stagedComposeResourcesDirectory.ioFileOrNull
            ?: binDir?.resolve(NATIVE_DESKTOP_COMPOSE_RESOURCES_ROOT_DIR)
        if (resourcesSrc != null && resourcesSrc.isDirectory) {
            val targetResourcesDir = usrBinDir.resolve(NATIVE_DESKTOP_COMPOSE_RESOURCES_ROOT_DIR)
            targetResourcesDir.mkdirs()
            fileOperations.copy { copySpec ->
                copySpec.duplicatesStrategy = DuplicatesStrategy.INCLUDE
                copySpec.from(resourcesSrc)
                copySpec.into(targetResourcesDir)
            }
        }

        // 3. Stage any shared libraries beside the linked binary into usr/lib/
        binDir?.listFiles()
            ?.filter { it.isFile && isLinuxSharedLibrary(it.name) }
            ?.forEach { libFile ->
                libFile.copyTo(usrLibDir.resolve(libFile.name), overwrite = true)
            }

        // 4. Stage extra Linux native resources (.so libs, libvlc/cef dirs) into usr/lib/
        if (!extraNativeResources.isEmpty) {
            fileOperations.copy { copySpec ->
                copySpec.duplicatesStrategy = DuplicatesStrategy.INCLUDE
                copySpec.from(extraNativeResources)
                copySpec.into(usrLibDir)
            }
        }

        // 5. Optional Linux icon PNG at AppDir root (<appName>.png and .DirIcon)
        val iconSrc = iconFile.ioFileOrNull?.takeIf { it.isFile }
        val hasIcon = if (iconSrc != null) {
            val ext = iconSrc.extension.ifEmpty { "png" }
            iconSrc.copyTo(appDir.resolve("$name.$ext"), overwrite = true)
            iconSrc.copyTo(appDir.resolve(".DirIcon"), overwrite = true)
            true
        } else {
            false
        }

        // 6. Generate <appName>.desktop
        val schemes = normalizeUrlSchemes(urlSchemes.orNull.orEmpty())
        val desktopContent = generateLinuxDesktopEntry(
            appName = name,
            appVersion = version,
            iconName = if (hasIcon) name else null,
            categories = desktopCategories.orNull.orEmpty().ifEmpty { listOf("Utility") },
            urlSchemes = schemes,
            description = appDescription.orNull
        )
        val desktopFile = appDir.resolve("$name.desktop")
        desktopFile.writeText(desktopContent, Charsets.UTF_8)

        // Optional desktop-file-validate check when available on PATH
        AppImageToolset.findDesktopFileValidate()?.let { validator ->
            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()
            val validationResult = execOperations.exec { spec ->
                spec.executable = validator.absolutePath
                spec.args(desktopFile.absolutePath)
                spec.standardOutput = stdout
                spec.errorOutput = stderr
                spec.isIgnoreExitValue = true
            }
            if (validationResult.exitValue != 0) {
                val msg = (stdout.toString(Charsets.UTF_8.name()) + "\n" + stderr.toString(Charsets.UTF_8.name())).trim()
                logger.warn("desktop-file-validate reported issues for ${desktopFile.name}:\n$msg")
            }
        }

        // 7. Generate executable AppRun script configuring APPDIR and LD_LIBRARY_PATH
        val appRunFile = appDir.resolve("AppRun")
        appRunFile.writeText(generateLinuxAppRunScript(name), Charsets.UTF_8)
        appRunFile.setExecutable(true, false)
    }
}

internal fun isWindowsRuntimeFile(fileName: String): Boolean =
    fileName.endsWith(".dll", ignoreCase = true) || fileName.equals("icudtl.dat", ignoreCase = true)

internal fun isLinuxSharedLibrary(fileName: String): Boolean =
    fileName.endsWith(".so") || fileName.contains(".so.")

internal fun normalizeUrlSchemes(schemes: List<String>): List<String> =
    schemes.mapNotNull { raw ->
        raw.trim()
            .removeSuffix("://")
            .removeSuffix(":")
            .trim()
            .lowercase()
            .takeIf { it.isNotEmpty() }
    }.distinct()

internal fun generateLinuxDesktopEntry(
    appName: String,
    appVersion: String,
    iconName: String?,
    categories: List<String>,
    urlSchemes: List<String>,
    description: String? = null
): String {
    val normalizedSchemes = normalizeUrlSchemes(urlSchemes)
    val normalizedCategories = categories
        .map { it.trim().trim(';') }
        .filter { it.isNotEmpty() }
        .ifEmpty { listOf("Utility") }

    val execToken = if (appName.any { it.isWhitespace() }) "\"$appName\"" else appName
    val execValue = if (normalizedSchemes.isNotEmpty()) "$execToken %u" else execToken

    return buildString {
        append("[Desktop Entry]\n")
        append("Type=Application\n")
        append("Name=").append(appName).append('\n')
        description?.trim()?.takeIf { it.isNotEmpty() }?.let { comment ->
            append("Comment=").append(comment).append('\n')
        }
        append("Exec=").append(execValue).append('\n')
        if (!iconName.isNullOrBlank()) {
            append("Icon=").append(iconName).append('\n')
        }
        append("Categories=").append(normalizedCategories.joinToString(";")).append(";\n")
        if (normalizedSchemes.isNotEmpty()) {
            append("MimeType=")
            append(normalizedSchemes.joinToString(";") { scheme -> "x-scheme-handler/$scheme" })
            append(";\n")
        }
        append("Terminal=false\n")
        append("X-AppImage-Version=").append(appVersion).append('\n')
    }
}

internal fun generateLinuxAppRunScript(appName: String): String {
    val escaped = appName
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("$", "\\$")
        .replace("`", "\\`")

    return buildString {
        append("#!/usr/bin/env sh\n")
        append("set -eu\n")
        append("SELF=\"\$(readlink -f \"\$0\" 2>/dev/null || printf '%s' \"\$0\")\"\n")
        append("HERE=\"\$(dirname \"\$SELF\")\"\n")
        append("export APPDIR=\"\$HERE\"\n")
        append("export LD_LIBRARY_PATH=\"\$HERE/usr/lib:\$HERE/usr/bin\${LD_LIBRARY_PATH:+:\$LD_LIBRARY_PATH}\"\n")
        append("exec \"\$HERE/usr/bin/").append(escaped).append("\" \"\$@\"\n")
    }
}

internal fun generateWindowsUrlSchemesMetadata(
    appName: String,
    appVersion: String,
    executableName: String,
    iconFileName: String?,
    description: String?,
    urlSchemes: List<String>
): String {
    val normalizedSchemes = normalizeUrlSchemes(urlSchemes)
    return buildString {
        append("app.name=").append(appName).append('\n')
        append("app.version=").append(appVersion).append('\n')
        append("app.executable=").append(executableName).append('\n')
        if (!iconFileName.isNullOrBlank()) {
            append("app.icon=").append(iconFileName).append('\n')
        }
        description?.trim()?.takeIf { it.isNotEmpty() }?.let { desc ->
            append("app.description=").append(desc).append('\n')
        }
        append("app.urlSchemes=").append(normalizedSchemes.joinToString(",")).append('\n')
    }
}

internal fun generateWindowsUrlSchemeRegistrationScript(
    appName: String,
    executableName: String,
    iconFileName: String?,
    urlSchemes: List<String>
): String {
    val normalizedSchemes = normalizeUrlSchemes(urlSchemes)
    val psAppName = appName.replace("'", "''")
    val psExeName = executableName.replace("'", "''")
    val psIconExpr = if (!iconFileName.isNullOrBlank()) {
        val psIcon = iconFileName.replace("'", "''")
        "Join-Path \$PSScriptRoot '$psIcon'"
    } else {
        "\"\$exePath,0\""
    }
    val schemesArray = normalizedSchemes.joinToString(", ") { "'${it.replace("'", "''")}'" }

    return buildString {
        append("param(\n")
        append("    [switch]\$Unregister\n")
        append(")\n")
        append("\$ErrorActionPreference = 'Stop'\n")
        append("\$exePath = Join-Path \$PSScriptRoot '").append(psExeName).append("'\n")
        append("\$iconPath = ").append(psIconExpr).append('\n')
        append("\$schemes = @(").append(schemesArray).append(")\n\n")
        append("foreach (\$scheme in \$schemes) {\n")
        append("    \$baseKey = \"HKCU:\\Software\\Classes\\\$scheme\"\n")
        append("    if (\$Unregister) {\n")
        append("        if (Test-Path \$baseKey) {\n")
        append("            Remove-Item -Path \$baseKey -Recurse -Force\n")
        append("        }\n")
        append("    } else {\n")
        append("        New-Item -Path \$baseKey -Force | Out-Null\n")
        append("        Set-ItemProperty -Path \$baseKey -Name '(default)' -Value \"URL:").append(psAppName).append(" Protocol\"\n")
        append("        New-ItemProperty -Path \$baseKey -Name 'URL Protocol' -Value '' -PropertyType String -Force | Out-Null\n")
        append("        New-Item -Path \"\$baseKey\\DefaultIcon\" -Force | Out-Null\n")
        append("        Set-ItemProperty -Path \"\$baseKey\\DefaultIcon\" -Name '(default)' -Value \$iconPath\n")
        append("        New-Item -Path \"\$baseKey\\shell\\open\\command\" -Force | Out-Null\n")
        append("        Set-ItemProperty -Path \"\$baseKey\\shell\\open\\command\" -Name '(default)' -Value \"\\\"\$exePath\\\" \\\"%1\\\"\"\n")
        append("    }\n")
        append("}\n")
    }
}
