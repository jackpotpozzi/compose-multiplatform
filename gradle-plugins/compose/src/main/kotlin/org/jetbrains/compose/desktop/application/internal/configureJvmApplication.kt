/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.desktop.application.internal

import org.gradle.api.DefaultTask
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.TaskProvider
import org.gradle.jvm.tasks.Jar
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.internal.nsis.GenerateNsisScriptTask
import org.jetbrains.compose.desktop.application.internal.nsis.NsisToolset
import org.jetbrains.compose.desktop.application.internal.nsis.PackageNsisTask
import org.jetbrains.compose.desktop.application.internal.validation.validatePackageVersions
import org.jetbrains.compose.desktop.application.tasks.*
import org.jetbrains.compose.desktop.nsis.NsisCompression
import org.jetbrains.compose.desktop.nsis.NsisUiStyle
import org.jetbrains.compose.desktop.nsis.WindowsInstallMode
import org.jetbrains.compose.desktop.tasks.AbstractJarsFlattenTask
import org.jetbrains.compose.desktop.tasks.AbstractUnpackDefaultComposeApplicationResourcesTask
import org.jetbrains.compose.internal.utils.*
import org.jetbrains.compose.internal.utils.provider

private val defaultJvmArgs = listOf("-D$CONFIGURE_SWING_GLOBALS=true")
internal const val composeDesktopTaskGroup = "compose desktop"

// todo: multiple launchers
// todo: file associations
// todo: use workers
internal fun JvmApplicationContext.configureJvmApplication() {
    if (app.isDefaultConfigurationEnabled) {
        configureDefaultApp()
    }

    validatePackageVersions()
    val commonTasks = configureCommonJvmDesktopTasks()
    configurePackagingTasks(commonTasks)
    copy(buildType = app.buildTypes.release).configurePackagingTasks(commonTasks)
    val needsWix = app.nativeDistributions.targetFormats.any {
        it == TargetFormat.Msi || it == TargetFormat.Exe
    }
    if (currentOS == OS.Windows && needsWix) {
        configureWix()
    }
}

internal class CommonJvmDesktopTasks(
    val unpackDefaultResources: TaskProvider<AbstractUnpackDefaultComposeApplicationResourcesTask>,
    val checkRuntime: TaskProvider<AbstractCheckNativeDistributionRuntime>,
    val suggestRuntimeModules: TaskProvider<AbstractSuggestModulesTask>,
    val prepareAppResources: TaskProvider<Sync>,
)

private fun JvmApplicationContext.configureCommonJvmDesktopTasks(): CommonJvmDesktopTasks {
    val unpackDefaultResources = tasks.register<AbstractUnpackDefaultComposeApplicationResourcesTask>(
        taskNameAction = "unpack",
        taskNameObject = "DefaultComposeDesktopJvmApplicationResources"
    ) {}

    val checkRuntime = tasks.register<AbstractCheckNativeDistributionRuntime>(
        taskNameAction = "check",
        taskNameObject = "runtime"
    ) {
        jdkHome.set(app.javaHomeProvider)
        aotModes.set(this@configureCommonJvmDesktopTasks.buildTypes.all.map { it.aot.mode })
        checkJdkVendor.set(ComposeProperties.checkJdkVendor(project.providers))
        jdkVersionProbeJar.from(
            project.detachedComposeGradleDependency(
                artifactId = "gradle-plugin-internal-jdk-version-probe"
            ).excludeTransitiveDependencies()
        )
    }

    val suggestRuntimeModules = tasks.register<AbstractSuggestModulesTask>(
        taskNameAction = "suggest",
        taskNameObject = "runtimeModules"
    ) {
        dependsOn(checkRuntime)
        javaHome.set(app.javaHomeProvider)
        modules.set(provider { app.nativeDistributions.modules })

        useAppRuntimeFiles { (jarFiles, mainJar) ->
            files.from(jarFiles)
            launcherMainJar.set(mainJar)
        }
    }

    val prepareAppResources = tasks.register<Sync>(
        taskNameAction = "prepare",
        taskNameObject = "appResources"
    ) {
        val appResourcesRootDir = app.nativeDistributions.appResourcesRootDir
        if (appResourcesRootDir.isPresent) {
            from(appResourcesRootDir.dir("common"))
            from(appResourcesRootDir.dir(currentOS.id))
            from(appResourcesRootDir.dir(currentTarget.id))
        }
        into(jvmTmpDirForTask())
    }

    return CommonJvmDesktopTasks(
        unpackDefaultResources = unpackDefaultResources,
        checkRuntime = checkRuntime,
        suggestRuntimeModules = suggestRuntimeModules,
        prepareAppResources = prepareAppResources,
    )
}

private fun JvmApplicationContext.configurePackagingTasks(
    commonTasks: CommonJvmDesktopTasks
) {
    val createRuntimeImage = tasks.register<AbstractJLinkTask>(
        taskNameAction = "create",
        taskNameObject = "runtimeImage"
    ) {
        dependsOn(commonTasks.checkRuntime)
        javaHome.set(app.javaHomeProvider)
        modules.set(provider { app.nativeDistributions.modules })
        includeAllModules.set(provider { app.nativeDistributions.includeAllModules })
        javaRuntimePropertiesFile.set(commonTasks.checkRuntime.flatMap { it.javaRuntimePropertiesFile })
        stripJreFonts.set(app.nativeDistributions.stripJreFonts)
        destinationDir.set(appTmpDir.dir("runtime"))
        stripNativeCommands.set(!buildType.aot.mode.generateJreClassesArchive)  // `java` is needed to generate the JRE CDS archive
        generateJreCdsArchive.set(buildType.aot.mode.generateJreClassesArchive)
    }

    val runProguard = if (buildType.proguard.isEnabled.orNull == true) {
        tasks.register<AbstractProguardTask>(
            taskNameAction = "proguard",
            taskNameObject = "Jars"
        ) {
            configureProguardTask(this, commonTasks.unpackDefaultResources)
        }
    } else null

    val createDistributableImpl = tasks.register<AbstractJPackageTask>(
        taskNameAction = "create",
        taskNameObject = "distributableImpl",
        args = listOf(TargetFormat.AppImage),
        isHidden = true,
    ) {
        configurePackageTask(
            packageTask = this,
            createRuntimeImage = createRuntimeImage,
            prepareAppResources = commonTasks.prepareAppResources,
            checkRuntime = commonTasks.checkRuntime,
            unpackDefaultResources = commonTasks.unpackDefaultResources,
            runProguard = runProguard
        )
    }

    val aotConfig = buildType.aot
    val createAotArchive = if (aotConfig.mode.needsTrainingRun) {
        tasks.register<AbstractCreateAotArchiveTask>(
            taskNameAction = "create",
            taskNameObject = "aotArchive",
            args = listOf(createDistributableImpl),
            isHidden = true,
        ) {
            dependsOn(createDistributableImpl)
            this.aotConfig.set(aotConfig)
        }
    } else null

    val createDistributable = tasks.register<AbstractCreateDistributableTask>(
        taskNameAction = "create",
        taskNameObject = "distributable",
    ) {
        dependsOn(createDistributableImpl)
        if (createAotArchive != null) {
            dependsOn(createAotArchive)
        }
        destinationDir.set(createDistributableImpl.flatMap { it.destinationDir })
    }

    val packageFormats = app.nativeDistributions.targetFormats.map { targetFormat ->
        if (targetFormat == TargetFormat.Nsis) {
            configureJvmNsisPackaging(
                createDistributable = createDistributable,
                unpackDefaultResources = commonTasks.unpackDefaultResources
            )
        } else {
            val packageFormat = tasks.register<AbstractJPackageTask>(
                taskNameAction = "package",
                taskNameObject = targetFormat.name,
                args = listOf(targetFormat)
            ) {
                configurePackageTask(
                    packageTask = this,
                    createAppImage = createDistributable,
                    checkRuntime = commonTasks.checkRuntime,
                    unpackDefaultResources = commonTasks.unpackDefaultResources
                )
            }

            if (targetFormat.isCompatibleWith(OS.MacOS)) {
                tasks.register<AbstractNotarizationTask>(
                    taskNameAction = "notarize",
                    taskNameObject = targetFormat.name,
                    args = listOf(targetFormat)
                ) {
                    dependsOn(packageFormat)
                    inputDir.set(packageFormat.flatMap { it.destinationDir })
                    configureCommonNotarizationSettings(this)
                }
            }

            packageFormat
        }
    }

    val packageForCurrentOS = tasks.register<DefaultTask>(
        taskNameAction = "package",
        taskNameObject = "distributionForCurrentOS"
    ) {
        dependsOn(packageFormats)
    }

    if (buildType === app.buildTypes.default) {
        // todo: remove
        tasks.register<DefaultTask>("package") {
            dependsOn(packageForCurrentOS)

            doLast {
                it.logger.error(
                    "'${it.name}' task is deprecated and will be removed in next releases. " +
                    "Use '${packageForCurrentOS.get().name}' task instead")
            }
        }
    }

    val flattenJars = tasks.register<AbstractJarsFlattenTask>(
        taskNameAction = "flatten",
        taskNameObject = "Jars"
    ) {
        configureFlattenJars(this, runProguard)
    }

    val packageUberJarForCurrentOS = tasks.register<Jar>(
        taskNameAction = "package",
        taskNameObject = "uberJarForCurrentOS"
    ) {
        configurePackageUberJarForCurrentOS(this, flattenJars)
    }

    val runDistributable = tasks.register<AbstractRunDistributableTask>(
        taskNameAction = "run",
        taskNameObject = "distributable",
        args = listOf(createDistributableImpl)
    ) {
        dependsOn(createDistributable)
    }

    val run = tasks.register<JavaExec>(taskNameAction = "run") {
        configureRunTask(this, commonTasks.prepareAppResources, runProguard)
    }
}

private fun JvmApplicationContext.configureProguardTask(
    proguard: AbstractProguardTask,
    unpackDefaultResources: TaskProvider<AbstractUnpackDefaultComposeApplicationResourcesTask>
): AbstractProguardTask = proguard.apply {
    val settings = buildType.proguard
    mainClass.set(app.mainClass)
    proguardVersion.set(settings.version)
    proguardFiles.from(proguardVersion.map { proguardVersion ->
        project.detachedDependency(groupId = "com.guardsquare", artifactId = "proguard-gradle", version = proguardVersion)
    })
    configurationFiles.from(settings.configurationFiles)
    // ProGuard uses -dontobfuscate option to turn off obfuscation, which is enabled by default
    // We want to disable obfuscation by default, because often
    // it is not needed, but makes troubleshooting much harder.
    // If obfuscation is turned off by default,
    // enabling (`isObfuscationEnabled.set(true)`) seems much better,
    // than disabling obfuscation disabling (`dontObfuscate.set(false)`).
    // That's why a task property is follows ProGuard design,
    // when our DSL does the opposite.
    dontobfuscate.set(settings.obfuscate.map { !it })
    dontoptimize.set(settings.optimize.map { !it })

    joinOutputJars.set(settings.joinOutputJars)

    dependsOn(unpackDefaultResources)
    defaultComposeRulesFile.set(unpackDefaultResources.flatMap { it.resources.defaultComposeProguardRules })

    maxHeapSize.set(settings.maxHeapSize)
    destinationDir.set(appTmpDir.dir("proguard"))
    javaHome.set(app.javaHomeProvider)

    useAppRuntimeFiles { files ->
        inputFiles.from(files.allRuntimeJars)
        mainJar.set(files.mainJar)
    }
}

private fun JvmApplicationContext.configurePackageTask(
    packageTask: AbstractJPackageTask,
    createAppImage: TaskProvider<AbstractCreateDistributableTask>? = null,
    createRuntimeImage: TaskProvider<AbstractJLinkTask>? = null,
    prepareAppResources: TaskProvider<Sync>? = null,
    checkRuntime: TaskProvider<AbstractCheckNativeDistributionRuntime>? = null,
    unpackDefaultResources: TaskProvider<AbstractUnpackDefaultComposeApplicationResourcesTask>,
    runProguard: Provider<AbstractProguardTask>? = null
) {
    packageTask.enabled = packageTask.targetFormat.isCompatibleWithCurrentOS

    createAppImage?.let { createAppImage ->
        packageTask.dependsOn(createAppImage)
        packageTask.appImage.set(createAppImage.flatMap { it.destinationDir })
    }

    createRuntimeImage?.let { createRuntimeImage ->
        packageTask.dependsOn(createRuntimeImage)
        packageTask.runtimeImage.set(createRuntimeImage.flatMap { it.destinationDir })
    }

    prepareAppResources?.let { prepareResources ->
        packageTask.dependsOn(prepareResources)
        val resourcesDir = packageTask.project.layout.dir(prepareResources.map { it.destinationDir })
        packageTask.appResourcesDir.set(resourcesDir)
    }

    checkRuntime?.let { checkRuntime ->
        packageTask.dependsOn(checkRuntime)
        packageTask.javaRuntimePropertiesFile.set(checkRuntime.flatMap { it.javaRuntimePropertiesFile })
    }

    this.configurePlatformSettings(packageTask, unpackDefaultResources)

    app.nativeDistributions.let { executables ->
        packageTask.packageName.set(packageNameProvider)
        packageTask.packageDescription.set(nullableProvider { executables.description })
        packageTask.packageCopyright.set(nullableProvider { executables.copyright })
        packageTask.packageVendor.set(nullableProvider { executables.vendor })
        packageTask.packageVersion.set(packageVersionFor(packageTask.targetFormat))
        packageTask.licenseFile.set(executables.licenseFile)
    }

    packageTask.destinationDir.set(app.nativeDistributions.outputBaseDir.map {
        it.dir("$appDirName/${packageTask.targetFormat.outputDirName}")
    })
    packageTask.javaHome.set(app.javaHomeProvider)

    if (runProguard != null) {
        packageTask.dependsOn(runProguard)
        packageTask.files.from(project.fileTree(runProguard.flatMap { it.destinationDir }))
        packageTask.launcherMainJar.set(runProguard.flatMap { it.mainJarInDestinationDir })
        packageTask.mangleJarFilesNames.set(false)
        packageTask.packageFromUberJar.set(runProguard.flatMap { it.joinOutputJars })
    } else {
        packageTask.useAppRuntimeFiles { (runtimeJars, mainJar) ->
            files.from(runtimeJars)
            launcherMainJar.set(mainJar)
        }
    }

    packageTask.launcherMainClass.set(nullableProvider { app.mainClass })
    packageTask.launcherJvmArgs.set(
        provider { defaultJvmArgs + buildType.aot.runtimeJvmArgs + app.jvmArgs }
    )
    packageTask.launcherArgs.set(provider { app.args })
}

internal fun JvmApplicationContext.configureCommonNotarizationSettings(
    notarizationTask: AbstractNotarizationTask
) {
    notarizationTask.nonValidatedNotarizationSettings = app.nativeDistributions.macOS.notarization
}

private fun <T : Any> TaskProvider<AbstractUnpackDefaultComposeApplicationResourcesTask>.get(
    fn: AbstractUnpackDefaultComposeApplicationResourcesTask.DefaultResourcesProvider.() -> Provider<T>
) = flatMap { fn(it.resources) }

internal fun JvmApplicationContext.configurePlatformSettings(
    packageTask: AbstractJPackageTask,
    defaultResources: TaskProvider<AbstractUnpackDefaultComposeApplicationResourcesTask>
) {
    packageTask.dependsOn(defaultResources)

    when (currentOS) {
        OS.Linux -> {
            app.nativeDistributions.linux.also { linux ->
                packageTask.linuxShortcut.set(provider { linux.shortcut })
                packageTask.linuxAppCategory.set(nullableProvider { linux.appCategory })
                packageTask.linuxAppRelease.set(nullableProvider { linux.appRelease })
                packageTask.linuxDebMaintainer.set(nullableProvider { linux.debMaintainer })
                packageTask.linuxMenuGroup.set(nullableProvider { linux.menuGroup })
                packageTask.linuxPackageName.set(nullableProvider { linux.packageName })
                packageTask.linuxRpmLicenseType.set(nullableProvider { linux.rpmLicenseType })
                packageTask.iconFile.set(linux.iconFile.orElse(defaultResources.get { linuxIcon }))
                packageTask.installationPath.set(linux.installationPath)
                packageTask.fileAssociations.set(provider { linux.fileAssociations })
            }
        }
        OS.Windows -> {
            app.nativeDistributions.windows.also { win ->
                packageTask.winConsole.set(provider { win.console })
                packageTask.winDirChooser.set(provider { win.dirChooser })
                packageTask.winPerUserInstall.set(provider { win.perUserInstall })
                packageTask.winShortcut.set(provider { win.shortcut })
                packageTask.winMenu.set(provider { win.menu })
                packageTask.winMenuGroup.set(nullableProvider { win.menuGroup })
                packageTask.winUpgradeUuid.set(nullableProvider { win.upgradeUuid })
                packageTask.iconFile.set(win.iconFile.orElse(defaultResources.get { windowsIcon }))
                packageTask.installationPath.set(win.installationPath)
                packageTask.fileAssociations.set(provider { win.fileAssociations })
            }
        }
        OS.MacOS -> {
            app.nativeDistributions.macOS.also { mac ->
                packageTask.macPackageName.set(nullableProvider { mac.packageName })
                packageTask.macDockName.set(
                    if (mac.setDockNameSameAsPackageName)
                        nullableProvider { mac.dockName }
                            .orElse(packageTask.macPackageName).orElse(packageTask.packageName)
                    else
                        nullableProvider { mac.dockName }
                )
                packageTask.macAppStore.set(mac.appStore)
                packageTask.macAppCategory.set(mac.appCategory)
                packageTask.macMinimumSystemVersion.set(mac.minimumSystemVersion)
                val defaultEntitlements = defaultResources.get { defaultEntitlements }
                packageTask.macEntitlementsFile.set(mac.entitlementsFile.orElse(defaultEntitlements))
                packageTask.macRuntimeEntitlementsFile.set(mac.runtimeEntitlementsFile.orElse(defaultEntitlements))
                packageTask.packageBuildVersion.set(packageBuildVersionFor(packageTask.targetFormat))
                packageTask.nonValidatedMacBundleID.set(nullableProvider { mac.bundleID })
                packageTask.macProvisioningProfile.set(mac.provisioningProfile)
                packageTask.macRuntimeProvisioningProfile.set(mac.runtimeProvisioningProfile)
                packageTask.macExtraPlistKeysRawXml.set(nullableProvider { mac.infoPlistSettings.extraKeysRawXml })
                packageTask.nonValidatedMacSigningSettings = app.nativeDistributions.macOS.signing
                packageTask.iconFile.set(mac.iconFile.orElse(defaultResources.get { macIcon }))
                packageTask.installationPath.set(mac.installationPath)
                packageTask.fileAssociations.set(provider { mac.fileAssociations })
            }
        }
    }
}

private fun JvmApplicationContext.configureRunTask(
    exec: JavaExec,
    prepareAppResources: TaskProvider<Sync>,
    runProguard: Provider<AbstractProguardTask>?
) {
    exec.dependsOn(prepareAppResources)

    exec.mainClass.set(nullableProvider { app.mainClass })
    exec.executable(javaExecutable(app.javaHome))
    exec.jvmArgs = arrayListOf<String>().apply {
        addAll(defaultJvmArgs)

        if (currentOS == OS.MacOS) {
            val file = app.nativeDistributions.macOS.iconFile.ioFileOrNull
            if (file != null) add("-Xdock:icon=$file")
        }

        addAll(app.jvmArgs)
        val appResourcesDir = prepareAppResources.get().destinationDir
        add("-D$APP_RESOURCES_DIR=${appResourcesDir.absolutePath}")
    }
    exec.args = app.args

    if (runProguard != null) {
        exec.dependsOn(runProguard)
        exec.classpath = project.fileTree(runProguard.flatMap { it.destinationDir })
    } else {
        exec.useAppRuntimeFiles { (runtimeJars, _) ->
            classpath = runtimeJars
        }
    }
}

private fun JvmApplicationContext.configureFlattenJars(
    flattenJars: AbstractJarsFlattenTask,
    runProguard: Provider<AbstractProguardTask>?
) {
    if (runProguard != null) {
        flattenJars.dependsOn(runProguard)
        flattenJars.inputFiles.from(runProguard.flatMap { it.destinationDir })
    } else {
        flattenJars.useAppRuntimeFiles { (runtimeJars, _) ->
            inputFiles.from(runtimeJars)
        }
    }

    flattenJars.flattenedJar.set(appTmpDir.file("flattenJars/flattened.jar"))
}

private fun JvmApplicationContext.configurePackageUberJarForCurrentOS(
    jar: Jar,
    flattenJars: Provider<AbstractJarsFlattenTask>
) {
    jar.dependsOn(flattenJars)
    jar.from(project.zipTree(flattenJars.flatMap { it.flattenedJar }))

    app.mainClass?.let { jar.manifest.attributes["Main-Class"] = it }
    jar.duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    jar.archiveAppendix.set(currentTarget.id)
    jar.archiveBaseName.set(packageNameProvider)
    jar.archiveVersion.set(packageVersionFor(TargetFormat.AppImage))
    jar.archiveClassifier.set(buildType.classifier)
    jar.destinationDirectory.set(jar.project.layout.buildDirectory.dir("compose/jars"))

    jar.doLast {
        jar.logger.lifecycle("The jar is written to ${jar.archiveFile.ioFile.canonicalPath}")
    }
}

private fun JvmApplicationContext.configureJvmNsisPackaging(
    createDistributable: TaskProvider<AbstractCreateDistributableTask>,
    unpackDefaultResources: TaskProvider<AbstractUnpackDefaultComposeApplicationResourcesTask>
): TaskProvider<PackageNsisTask> {
    val pkgNameProvider = packageNameProvider
    val pkgVersionProvider = packageVersionFor(TargetFormat.Nsis)
    val winSettings = app.nativeDistributions.windows
    val dists = app.nativeDistributions

    val stagedAppDirProvider = createDistributable
        .flatMap { it.destinationDir }
        .zip(pkgNameProvider) { distDir, name -> distDir.dir(name) }

    val installerFileProvider = dists.outputBaseDir
        .zip(pkgNameProvider) { baseDir, name ->
            baseDir.dir("$appDirName/${TargetFormat.Nsis.outputDirName}") to name
        }
        .zip(pkgVersionProvider) { (outDir, name), version ->
            outDir.file("$name-$version-Setup-x64.exe")
        }

    val scriptDirProvider = appTmpDir.dir("nsis")

    val generateScript = tasks.register<GenerateNsisScriptTask>(
        taskNameAction = "generate",
        taskNameObject = "jvmNsisScript"
    ) {
        enabled = TargetFormat.Nsis.isCompatibleWithCurrentOS
        dependsOn(createDistributable, unpackDefaultResources)

        appName.set(pkgNameProvider)
        appVersion.set(pkgVersionProvider)
        executableName.set(pkgNameProvider.map { name ->
            if (name.endsWith(".exe", ignoreCase = true)) name else "$name.exe"
        })
        vendor.set(nullableProvider { dists.vendor })
        appDescription.set(nullableProvider { dists.description })
        copyright.set(nullableProvider { dists.copyright })
        upgradeUuid.set(nullableProvider { winSettings.upgradeUuid })
        installMode.set(provider {
            if (winSettings.perUserInstall) WindowsInstallMode.PER_USER else WindowsInstallMode.PER_MACHINE
        })
        installerUi.set(NsisUiStyle.WIZARD)
        dirChooser.set(provider { winSettings.dirChooser })
        desktopShortcut.set(provider { winSettings.shortcut })
        startMenuGroup.set(provider { winSettings.menuGroup.orEmpty() })
        autostartOption.set(false)
        launchAfterInstall.set(true)
        compression.set(NsisCompression.LZMA_SOLID)
        minWindowsBuild.set(19041)
        languages.set(listOf("English"))
        urlSchemes.set(emptyList())
        fileAssociations.set(provider { winSettings.fileAssociations.toList() })
        appDataPaths.set(emptyList())
        preInstallExitArg.set("--exit")
        preUninstallArg.set("")
        preUninstallRemoveDataArg.set("")
        iconFile.set(winSettings.iconFile.orElse(unpackDefaultResources.get { windowsIcon }))
        licenseFile.set(dists.licenseFile)
        stagedAppDir.set(stagedAppDirProvider)
        targetInstallerFile.set(installerFileProvider)
        scriptOutputDir.set(scriptDirProvider)
        mainScriptFile.set(scriptDirProvider.map { it.file("installer.nsi") })
    }

    val managedNsis = NsisToolset.registerManagedDownloadIfEnabled(project)

    return tasks.register<PackageNsisTask>(
        taskNameAction = "package",
        taskNameObject = TargetFormat.Nsis.name
    ) {
        enabled = TargetFormat.Nsis.isCompatibleWithCurrentOS
        dependsOn(generateScript, createDistributable)
        if (managedNsis != null) {
            dependsOn(managedNsis.first)
            managedNsisDir.set(managedNsis.second)
        }
        scriptDir.set(generateScript.flatMap { it.scriptOutputDir })
        mainScriptFile.set(generateScript.flatMap { it.mainScriptFile })
        stagedAppDir.set(stagedAppDirProvider)
        nsisPathProperty.set(project.providers.gradleProperty(NsisToolset.NSIS_PATH_PROPERTY))
        nsisPathEnv.set(project.providers.environmentVariable(NsisToolset.NSIS_PATH_ENV_VAR))
        signingEnabled.set(false)
        uninstallerSigningWorkaround.set(true)
        outputInstallerFile.set(installerFileProvider)
    }
}