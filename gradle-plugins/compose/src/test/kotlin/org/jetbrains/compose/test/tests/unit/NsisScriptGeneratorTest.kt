/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.test.tests.unit

import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.compose.ComposeExtension
import org.jetbrains.compose.desktop.DesktopExtension
import org.jetbrains.compose.desktop.NativeDesktopExtension
import org.jetbrains.compose.desktop.application.dsl.FileAssociation
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.internal.DOWNLOAD_WIX_TOOLSET_TASK_NAME
import org.jetbrains.compose.desktop.application.internal.configureDesktop
import org.jetbrains.compose.desktop.application.internal.nsis.NsisInstallerConfig
import org.jetbrains.compose.desktop.application.internal.nsis.NsisScriptGenerator
import org.jetbrains.compose.desktop.application.internal.nsis.NsisToolset
import org.jetbrains.compose.desktop.application.internal.nsis.UTF8_BOM
import org.jetbrains.compose.desktop.application.internal.nsis.WindowsPeResources
import org.jetbrains.compose.desktop.nsis.NsisCompression
import org.jetbrains.compose.desktop.nsis.NsisUiStyle
import org.jetbrains.compose.desktop.nsis.WindowsInstallMode
import org.jetbrains.compose.internal.utils.OS
import org.jetbrains.compose.internal.utils.currentOS
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

class NsisScriptGeneratorTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun testDeterministicFileManifestAndNoRecursiveInstDirDelete() {
        val stagedDir = tempDir.resolve("staged-app").apply { mkdirs() }
        stagedDir.resolve("BeatON.exe").writeText("MZ-APP")
        stagedDir.resolve("skiko.dll").writeText("DLL")
        stagedDir.resolve("plugins/access").apply { mkdirs() }.resolve("b_plugin.dll").writeText("B")
        stagedDir.resolve("plugins/access").resolve("a_plugin.dll").writeText("A")
        stagedDir.resolve("plugins/video/hw").apply { mkdirs() }.resolve("dxva.dll").writeText("DXVA")
        stagedDir.resolve("compose-resources/empty-dir").mkdirs()

        val manifest1 = NsisScriptGenerator.generateFileManifests(stagedDir)
        val manifest2 = NsisScriptGenerator.generateFileManifests(stagedDir)

        assertEquals(manifest1.installFilesNsh, manifest2.installFilesNsh, "Manifest must be deterministic")
        assertEquals(manifest1.uninstallFilesNsh, manifest2.uninstallFilesNsh)
        assertTrue(manifest1.installFilesNsh.startsWith(UTF8_BOM), "install-files.nsh must start with UTF-8 BOM")
        assertTrue(manifest1.uninstallFilesNsh.startsWith(UTF8_BOM), "uninstall-files.nsh must start with UTF-8 BOM")
        assertEquals(5, manifest1.fileCount)
        assertTrue(manifest1.estimatedSizeKiB >= 1L)

        // Verify sorted file order inside a directory
        val idxA = manifest1.installFilesNsh.indexOf("a_plugin.dll")
        val idxB = manifest1.installFilesNsh.indexOf("b_plugin.dll")
        assertTrue(idxA in 1 until idxB, "Files must be sorted lexicographically")

        // Verify explicit Delete /REBOOTOK and deepest-first RMDir /REBOOTOK
        assertTrue(manifest1.uninstallFilesNsh.contains("""Delete /REBOOTOK "${'$'}INSTDIR\BeatON.exe""""))
        assertTrue(manifest1.uninstallFilesNsh.contains("""Delete /REBOOTOK "${'$'}INSTDIR\plugins\video\hw\dxva.dll""""))
        val idxDeep = manifest1.uninstallFilesNsh.indexOf("""RMDir /REBOOTOK "${'$'}INSTDIR\plugins\video\hw"""")
        val idxMid = manifest1.uninstallFilesNsh.indexOf("""RMDir /REBOOTOK "${'$'}INSTDIR\plugins\video"""")
        val idxRoot = manifest1.uninstallFilesNsh.indexOf("""RMDir /REBOOTOK "${'$'}INSTDIR\plugins"""")
        assertTrue(idxDeep in 1 until idxMid && idxMid < idxRoot, "RMDir entries must be sorted deepest-first")

        // CRITICAL safety rule: NEVER emit RMDir /r "$INSTDIR"
        assertFalse(manifest1.uninstallFilesNsh.contains("RMDir /r"))
    }

    @Test
    fun testOpenSenseWizardScriptFeaturesAndEscaping() {
        val stagedDir = tempDir.resolve("app").apply { mkdirs() }
        stagedDir.resolve("BeatON.exe").writeText("EXE")
        val license = tempDir.resolve("LICENSE.txt").apply { writeText("Apache 2.0") }
        val headerPng = createTestPng(tempDir.resolve("header.png"), 150, 57, Color(20, 40, 80, 200))
        val sidebarPng = createTestPng(tempDir.resolve("sidebar.png"), 164, 314, Color(10, 10, 15, 255))

        val config = NsisInstallerConfig(
            appName = "BeatON",
            appVersion = "2.5.3-rc1",
            executableName = "BeatON.exe",
            stagedAppDir = stagedDir,
            outputInstallerFile = tempDir.resolve("out/BeatON-2.5.3-rc1-Setup-x64.exe"),
            vendor = "Monogon Labs",
            description = "BeatON Native Player",
            copyright = "Copyright 2026 Monogon",
            identifier = "com.monogon.beaton.desktop",
            upgradeUuid = "7E6A9C31-1111-4444-8888-1234567890AB",
            installMode = WindowsInstallMode.PER_USER,
            installerUi = NsisUiStyle.WIZARD,
            dirChooser = true,
            desktopShortcut = true,
            startMenuGroup = "Monogon",
            autostartOption = true,
            launchAfterInstall = true,
            compression = NsisCompression.LZMA_SOLID,
            minWindowsBuild = 19041,
            languages = listOf("German", "English", "Russian", "german"),
            urlSchemes = listOf("BeatON://", "beaton-auth"),
            fileAssociations = listOf(
                FileAssociation("audio/flac", ".flac", "FLAC Audio"),
                FileAssociation("application/x-beaton-playlist", "bpl", "BeatON Playlist")
            ),
            appDataPaths = listOf("\$LOCALAPPDATA\\BeatON", "\$APPDATA\\BeatON"),
            preInstallExitArg = "--exit",
            preUninstallArg = "--uninstall",
            preUninstallRemoveDataArg = "--remove-data",
            headerImageFile = headerPng,
            sidebarImageFile = sidebarPng,
            licenseFile = license,
            customPreInstallNsi = "DetailPrint \"Custom pre-install\"",
            customPostInstallNsi = "DetailPrint \"Custom post-install\"",
            customPreUninstallNsi = "DetailPrint \"Custom pre-uninstall\""
        )

        val scriptDir = tempDir.resolve("nsis-build")
        val generated = NsisScriptGenerator.writeInstallerArtifacts(config, scriptDir)
        val nsi = generated.mainScriptFile.readText(Charsets.UTF_8)

        // UTF-8 BOM + Unicode + DPI + compression
        assertTrue(nsi.startsWith(UTF8_BOM), "installer.nsi must have UTF-8 BOM")
        assertTrue(nsi.contains("Unicode true"))
        assertTrue(nsi.contains("ManifestDPIAware true"))
        assertTrue(nsi.contains("ManifestSupportedOS all"))
        assertTrue(nsi.contains("SetCompressor /SOLID lzma"))
        assertTrue(nsi.contains("SetCompressorDictSize 64"))
        assertTrue(nsi.contains("RequestExecutionLevel user"))
        assertTrue(nsi.contains("SetRegView 64"))

        // Normalized 4-part VIProductVersion
        assertTrue(nsi.contains("VIProductVersion \"2.5.3.0\""))
        assertTrue(nsi.contains("!define PUBLISHER \"Monogon Labs\""))
        assertTrue(nsi.contains("VIAddVersionKey /LANG=\${LANG_ENGLISH} \"CompanyName\" \"\${PUBLISHER}\""))
        assertTrue(nsi.contains("VIAddVersionKey /LANG=\${LANG_ENGLISH} \"LegalCopyright\" \"Copyright 2026 Monogon\""))

        // PNG -> 24-bit BMP conversion
        assertNotNull(generated.headerBitmapFile)
        assertNotNull(generated.sidebarBitmapFile)
        assertIs24BitBmp(generated.headerBitmapFile!!)
        assertIs24BitBmp(generated.sidebarBitmapFile!!)
        assertTrue(nsi.contains("!define MUI_HEADERIMAGE"))
        assertTrue(nsi.contains("!define MUI_WELCOMEFINISHPAGE_BITMAP"))

        // Wizard pages
        assertTrue(nsi.contains("!insertmacro MUI_PAGE_WELCOME"))
        assertTrue(nsi.contains("!insertmacro MUI_PAGE_LICENSE"))
        assertTrue(nsi.contains("!insertmacro MUI_PAGE_COMPONENTS"))
        assertTrue(nsi.contains("!insertmacro MUI_PAGE_DIRECTORY"))
        assertTrue(nsi.contains("!insertmacro MUI_PAGE_INSTFILES"))
        assertTrue(nsi.contains("!insertmacro MUI_PAGE_FINISH"))

        // Languages: English first, deduplicated, LangStrings defined for all languages
        val engIdx = nsi.indexOf("!insertmacro MUI_LANGUAGE \"English\"")
        val gerIdx = nsi.indexOf("!insertmacro MUI_LANGUAGE \"German\"")
        val rusIdx = nsi.indexOf("!insertmacro MUI_LANGUAGE \"Russian\"")
        assertTrue(engIdx in 1 until gerIdx && gerIdx < rusIdx)
        assertTrue(nsi.contains("LangString Inst_SecCore \${LANG_ENGLISH}"))
        assertTrue(nsi.contains("LangString Inst_SecCore \${LANG_GERMAN}"))
        assertTrue(nsi.contains("LangString Inst_SecCore \${LANG_RUSSIAN}"))

        // Upgrade UUID, InstallLocation reuse, shortcut preservation, CLI flags
        assertTrue(nsi.contains("!define PRODUCT_KEY \"7E6A9C31-1111-4444-8888-1234567890AB\""))
        assertTrue(nsi.contains("""ReadRegStr ${'$'}0 ${'$'}{UNINSTALL_ROOT} "${'$'}{UNINSTALL_KEY}" "InstallLocation""""))
        assertTrue(nsi.contains("!insertmacro UnselectSection \${SecStartMenu}"))
        assertTrue(nsi.contains("!insertmacro UnselectSection \${SecDesktop}"))
        assertTrue(nsi.contains("\"/NoShortcuts\""))
        assertTrue(nsi.contains("\"/NS\""))
        assertTrue(nsi.contains("\"/Relaunch\""))
        assertTrue(nsi.contains("\"/R\""))
        assertTrue(nsi.contains("\"/Update\""))

        // Running process exit & uninstall hooks & protected appDataPaths
        assertTrue(nsi.contains("""ExecWait '"${'$'}INSTDIR\${'$'}{APP_EXE}" --exit'"""))
        assertTrue(nsi.contains("""ExecWait '"${'$'}INSTDIR\${'$'}{APP_EXE}" --uninstall --remove-data'"""))
        assertTrue(nsi.contains("""ExecWait '"${'$'}INSTDIR\${'$'}{APP_EXE}" --uninstall'"""))
        assertTrue(nsi.contains("/SD IDNO IDNO keep_user_data"))
        assertTrue(nsi.contains("""RMDir /r "${'$'}LOCALAPPDATA\BeatON""""))
        assertTrue(nsi.contains("""RMDir /r "${'$'}APPDATA\BeatON""""))
        assertFalse(nsi.contains("""RMDir /r "${'$'}INSTDIR""""))

        // AppUserModelID COM macro + URL schemes + File associations + SHChangeNotify
        assertTrue(nsi.contains("SHGetPropertyStoreFromParsingName"))
        assertTrue(nsi.contains("!insertmacro SetShortcutAppUserModelId"))
        assertTrue(nsi.contains("""Software\Classes\beaton"""))
        assertTrue(nsi.contains("""Software\Classes\beaton-auth"""))
        assertTrue(nsi.contains("""Software\Classes\.flac"""))
        assertTrue(nsi.contains("""Software\Classes\.bpl"""))
        assertTrue(nsi.contains("shell32::SHChangeNotify"))

        // Custom snippets & two-pass signing guards
        assertTrue(nsi.contains("Custom pre-install"))
        assertTrue(nsi.contains("Custom post-install"))
        assertTrue(nsi.contains("Custom pre-uninstall"))
        assertTrue(nsi.contains("!ifdef EXTRACT_UNINSTALLER_ONLY"))
        assertTrue(nsi.contains("!ifdef PREBUILT_UNINSTALLER"))
    }

    @Test
    fun testOneClickAndDualInstallModeGeneration() {
        val stagedDir = tempDir.resolve("app-oc").apply { mkdirs() }
        stagedDir.resolve("Demo.exe").writeText("EXE")
        val manifest = NsisScriptGenerator.generateFileManifests(stagedDir)

        val oneClickNsi = NsisScriptGenerator.generateInstallerScript(
            config = NsisInstallerConfig(
                appName = "Demo",
                appVersion = "1.0.0",
                executableName = "Demo.exe",
                stagedAppDir = stagedDir,
                outputInstallerFile = tempDir.resolve("Demo-Setup.exe"),
                installMode = WindowsInstallMode.PER_USER,
                installerUi = NsisUiStyle.ONE_CLICK,
                launchAfterInstall = true,
                compression = NsisCompression.ZLIB
            ),
            manifest = manifest
        )
        assertTrue(oneClickNsi.contains("AutoCloseWindow true"))
        assertTrue(oneClickNsi.contains("SetCompressor /SOLID zlib"))
        assertFalse(oneClickNsi.contains("!insertmacro MUI_PAGE_WELCOME"))
        assertFalse(oneClickNsi.contains("!insertmacro MUI_PAGE_DIRECTORY"))
        assertFalse(oneClickNsi.contains("!insertmacro MUI_PAGE_COMPONENTS"))
        assertTrue(oneClickNsi.contains("!insertmacro MUI_PAGE_INSTFILES"))
        assertTrue(oneClickNsi.contains("\${IfNot} \${Silent}"))

        val dualNsi = NsisScriptGenerator.generateInstallerScript(
            config = NsisInstallerConfig(
                appName = "DemoDual",
                appVersion = "1.0.0",
                executableName = "DemoDual.exe",
                stagedAppDir = stagedDir,
                outputInstallerFile = tempDir.resolve("DemoDual-Setup.exe"),
                installMode = WindowsInstallMode.DUAL,
                installerUi = NsisUiStyle.WIZARD
            ),
            manifest = manifest
        )
        assertTrue(dualNsi.contains("!include \"MultiUser.nsh\""))
        assertTrue(dualNsi.contains("!insertmacro MULTIUSER_PAGE_INSTALLMODE"))
        assertTrue(dualNsi.contains("!insertmacro MULTIUSER_INIT"))
        assertTrue(dualNsi.contains("!insertmacro MULTIUSER_UNINIT"))
        assertTrue(dualNsi.contains("!define UNINSTALL_ROOT SHCTX"))
    }

    @Test
    fun testNsisToolsetResolutionOrder() {
        val exeName = NsisToolset.makensisFileName(OS.Windows)
        val dirExplicit = tempDir.resolve("nsis-explicit").apply { mkdirs() }
        val explicitExe = dirExplicit.resolve(exeName).apply { writeText("explicit") }
        val dirProp = tempDir.resolve("nsis-prop").apply { mkdirs() }
        val propExe = dirProp.resolve(exeName).apply { writeText("prop") }
        val dirEnv = tempDir.resolve("nsis-env").apply { mkdirs() }
        val envExe = dirEnv.resolve(exeName).apply { writeText("env") }
        val dirPath = tempDir.resolve("nsis-path").apply { mkdirs() }
        val pathExe = dirPath.resolve(exeName).apply { writeText("path") }
        val dirStd = tempDir.resolve("nsis-std").apply { mkdirs() }
        val stdExe = dirStd.resolve(exeName).apply { writeText("std") }
        val dirManaged = tempDir.resolve("nsis-managed/nsis-3.11").apply { mkdirs() }
        val managedExe = dirManaged.resolve(exeName).apply { writeText("managed") }

        // 1. Explicit wins over everything
        assertEquals(
            explicitExe.canonicalFile,
            NsisToolset.resolveMakensis(
                explicitToolDir = dirExplicit,
                gradlePropertyPath = dirProp.absolutePath,
                envNsisPath = dirEnv.absolutePath,
                managedNsisDir = tempDir.resolve("nsis-managed"),
                systemPath = dirPath.absolutePath,
                standardWindowsDirs = listOf(dirStd),
                os = OS.Windows
            ).canonicalFile
        )
        // 2. Gradle property wins over env / PATH / standard / managed
        assertEquals(
            propExe.canonicalFile,
            NsisToolset.resolveMakensis(
                gradlePropertyPath = dirProp.absolutePath,
                envNsisPath = dirEnv.absolutePath,
                managedNsisDir = tempDir.resolve("nsis-managed"),
                systemPath = dirPath.absolutePath,
                standardWindowsDirs = listOf(dirStd),
                os = OS.Windows
            ).canonicalFile
        )
        // 3. Env var wins over PATH / standard / managed
        assertEquals(
            envExe.canonicalFile,
            NsisToolset.resolveMakensis(
                envNsisPath = dirEnv.absolutePath,
                managedNsisDir = tempDir.resolve("nsis-managed"),
                systemPath = dirPath.absolutePath,
                standardWindowsDirs = listOf(dirStd),
                os = OS.Windows
            ).canonicalFile
        )
        // 4. PATH wins over standard / managed
        assertEquals(
            pathExe.canonicalFile,
            NsisToolset.resolveMakensis(
                managedNsisDir = tempDir.resolve("nsis-managed"),
                systemPath = dirPath.absolutePath,
                standardWindowsDirs = listOf(dirStd),
                os = OS.Windows
            ).canonicalFile
        )
        // 5. Standard dir wins over managed
        assertEquals(
            stdExe.canonicalFile,
            NsisToolset.resolveMakensis(
                managedNsisDir = tempDir.resolve("nsis-managed"),
                systemPath = "",
                standardWindowsDirs = listOf(dirStd),
                os = OS.Windows
            ).canonicalFile
        )
        // 6. Managed cache directory with nested `nsis-3.11/` resolves cleanly
        assertEquals(
            managedExe.canonicalFile,
            NsisToolset.resolveMakensis(
                managedNsisDir = tempDir.resolve("nsis-managed"),
                systemPath = "",
                standardWindowsDirs = emptyList(),
                os = OS.Windows
            ).canonicalFile
        )
    }

    @Test
    fun testJvmTargetFormatNsisDoesNotTriggerWixConfiguration() {
        val project = ProjectBuilder.builder()
            .withName("JvmNsisApp")
            .withProjectDir(tempDir)
            .build()
        project.pluginManager.apply("org.jetbrains.compose")
        val composeExt = project.extensions.getByType(ComposeExtension::class.java)
        val desktopExt = composeExt.extensions.getByName("desktop") as DesktopExtension
        desktopExt.application { app ->
            app.mainClass = "MainKt"
            app.nativeDistributions { dist ->
                dist.targetFormats(TargetFormat.Nsis)
                dist.packageName = "JvmNsisApp"
                dist.packageVersion = "1.2.3"
            }
        }
        configureDesktop(project, desktopExt)

        assertNull(
            project.rootProject.tasks.findByName(DOWNLOAD_WIX_TOOLSET_TASK_NAME),
            "WiX download task must NOT be registered when only TargetFormat.Nsis is configured"
        )
        assertNotNull(project.tasks.findByName("generateJvmNsisScript"))
        assertNotNull(project.tasks.findByName("packageNsis"))
        assertNotNull(project.tasks.findByName("generateReleaseJvmNsisScript"))
        assertNotNull(project.tasks.findByName("packageReleaseNsis"))
        assertEquals(".exe", TargetFormat.Nsis.fileExt)
    }

    @Test
    fun testNativeDesktopDslWindowsAndLinuxSettings() {
        val project = ProjectBuilder.builder()
            .withName("BeatON")
            .withProjectDir(tempDir)
            .build()
        project.pluginManager.apply("org.jetbrains.compose")
        val composeExt = project.extensions.getByType(ComposeExtension::class.java)
        val nativeDesktop = composeExt.extensions.getByName("nativeDesktop") as NativeDesktopExtension

        // Defaults
        assertEquals("", nativeDesktop.vendor.get())
        assertEquals(WindowsInstallMode.PER_USER, nativeDesktop.windows.installMode.get())
        assertEquals(NsisUiStyle.WIZARD, nativeDesktop.windows.installerUi.get())
        assertTrue(nativeDesktop.windows.dirChooser.get())
        assertTrue(nativeDesktop.windows.desktopShortcut.get())
        assertFalse(nativeDesktop.windows.autostartOption.get())
        assertTrue(nativeDesktop.windows.launchAfterInstall.get())
        assertEquals(NsisCompression.LZMA_SOLID, nativeDesktop.windows.compression.get())
        assertEquals(19041, nativeDesktop.windows.minWindowsBuild.get())
        assertEquals(listOf("English"), nativeDesktop.windows.languages.get())
        assertEquals("--exit", nativeDesktop.windows.preInstallExitArg.get())
        assertEquals("--uninstall", nativeDesktop.windows.preUninstallArg.get())
        assertEquals("--remove-data", nativeDesktop.windows.preUninstallRemoveDataArg.get())
        assertTrue(nativeDesktop.windows.embedPeResources.get())
        assertTrue(nativeDesktop.linux.appImageEnabled.get())
        assertEquals("zstd", nativeDesktop.linux.appImageCompression.get())

        // Mutate via DSL blocks
        nativeDesktop.vendor.set("Monogon")
        nativeDesktop.copyright.set("Copyright 2026")
        nativeDesktop.identifier.set("com.monogon.beaton.desktop")
        nativeDesktop.windows { win ->
            win.upgradeUuid.set("beaton-uuid")
            win.installMode.set(WindowsInstallMode.DUAL)
            win.installerUi.set(NsisUiStyle.ONE_CLICK)
            win.fileAssociation("audio/flac", "flac", "FLAC Audio")
            win.branding { b ->
                b.headerImage.set(tempDir.resolve("h.png"))
            }
            win.signing { s ->
                s.enabled.set(true)
                s.signCommand.set("signtool sign /fd sha256 {file}")
            }
        }
        nativeDesktop.linux { lin ->
            lin.appImageCompression.set("gzip")
            lin.appImageUpdateInfo.set("gh-releases-zsync|monogon|beaton|latest|*.AppImage.zsync")
        }

        assertEquals("Monogon", nativeDesktop.vendor.get())
        assertEquals("com.monogon.beaton.desktop", nativeDesktop.identifier.get())
        assertEquals(WindowsInstallMode.DUAL, nativeDesktop.windows.installMode.get())
        assertEquals(NsisUiStyle.ONE_CLICK, nativeDesktop.windows.installerUi.get())
        assertEquals(1, nativeDesktop.windows.fileAssociations.get().size)
        assertTrue(nativeDesktop.windows.signing.enabled.get())
        assertEquals("gzip", nativeDesktop.linux.appImageCompression.get())
    }

    @Test
    fun testLiveWindowsNsisInstallUpgradeAndUninstallSandbox() {
        assumeTrue(currentOS == OS.Windows, "Live NSIS execution requires Windows")
        val makensis = NsisToolset.findInstalledMakensis()
        assumeTrue(makensis != null, "Live NSIS test requires local makensis.exe")

        val uniqueToken = UUID.randomUUID().toString().replace("-", "").take(10)
        val appName = "ComposeNsisTest_$uniqueToken"
        val upgradeUuid = "ComposeNsisTestUuid_$uniqueToken"
        val scheme = "cmptest$uniqueToken"
        val fileExt = "cmp$uniqueToken"
        val identifier = "org.jetbrains.compose.test.$uniqueToken"

        val installDir = tempDir.resolve("sandbox-install").apply { mkdirs() }
        val appDataDir = tempDir.resolve("sandbox-appdata").apply { mkdirs() }
        val userDataFile = appDataDir.resolve("settings.json").apply { writeText("""{"keep":true}""") }

        // Compile tiny harmless PE stub if gcc is available, otherwise disable --exit/--uninstall invocation
        val dummyExe = createHarmlessStubExe(tempDir.resolve("stub-build"), "$appName.exe")
        val hasRealStubExe = dummyExe != null

        val v1Dir = tempDir.resolve("v1-stage").apply { mkdirs() }
        if (dummyExe != null) {
            dummyExe.copyTo(v1Dir.resolve("$appName.exe"), overwrite = true)
        } else {
            v1Dir.resolve("$appName.exe").writeText("MZ-DUMMY-V1")
        }
        v1Dir.resolve("v1-only.txt").writeText("obsolete-in-v2")
        v1Dir.resolve("sub").apply { mkdirs() }.resolve("shared.txt").writeText("v1-shared")

        val v2Dir = tempDir.resolve("v2-stage").apply { mkdirs() }
        if (dummyExe != null) {
            dummyExe.copyTo(v2Dir.resolve("$appName.exe"), overwrite = true)
        } else {
            v2Dir.resolve("$appName.exe").writeText("MZ-DUMMY-V2")
        }
        v2Dir.resolve("v2-new.txt").writeText("fresh-in-v2")
        v2Dir.resolve("sub").apply { mkdirs() }.resolve("shared.txt").writeText("v2-shared")

        val outDir = tempDir.resolve("out").apply { mkdirs() }
        val v1Setup = outDir.resolve("$appName-1.0.0-Setup-x64.exe")
        val v2Setup = outDir.resolve("$appName-2.0.0-Setup-x64.exe")
        val headerPng = createTestPng(tempDir.resolve("hdr.png"), 150, 57, Color(30, 60, 120))

        val desktopDir = queryKnownShellFolder("Desktop")
        val startMenuProgramsDir = queryKnownShellFolder("Programs")
        val desktopLnk = desktopDir.resolve("$appName.lnk")
        val startMenuLnk = startMenuProgramsDir.resolve("$appName.lnk")

        val arpRegPath = """HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\$upgradeUuid"""
        val schemeRegPath = """HKCU\Software\Classes\$scheme"""
        val extRegPath = """HKCU\Software\Classes\.$fileExt"""
        val progIdRegPath = """HKCU\Software\Classes\$identifier.$fileExt"""

        try {
            // Compile v1 installer
            val v1Generated = NsisScriptGenerator.writeInstallerArtifacts(
                config = NsisInstallerConfig(
                    appName = appName,
                    appVersion = "1.0.0",
                    executableName = "$appName.exe",
                    stagedAppDir = v1Dir,
                    outputInstallerFile = v1Setup,
                    vendor = "JetBrains Compose Test",
                    description = "NSIS Live Sandbox Test",
                    identifier = identifier,
                    upgradeUuid = upgradeUuid,
                    installMode = WindowsInstallMode.PER_USER,
                    installerUi = NsisUiStyle.WIZARD,
                    desktopShortcut = true,
                    urlSchemes = listOf(scheme),
                    fileAssociations = listOf(FileAssociation("application/x-compose-test", fileExt, "Compose Test File")),
                    appDataPaths = listOf(appDataDir.absolutePath),
                    preInstallExitArg = if (hasRealStubExe) "--exit" else "",
                    preUninstallArg = if (hasRealStubExe) "--uninstall" else "",
                    preUninstallRemoveDataArg = if (hasRealStubExe) "--remove-data" else "",
                    headerImageFile = headerPng
                ),
                scriptDir = tempDir.resolve("v1-nsis")
            )
            runProcess(makensis!!, listOf("/V3", v1Generated.mainScriptFile.absolutePath), v1Generated.scriptDir)
            assertTrue(v1Setup.isFile && v1Setup.length() > 10_000, "v1 Setup.exe must be produced")

            // 1. Silent v1 install to custom /D= folder
            runProcess(v1Setup, listOf("/S", "/D=${installDir.absolutePath}"), tempDir)
            assertTrue(installDir.resolve("$appName.exe").isFile)
            assertEquals("obsolete-in-v2", installDir.resolve("v1-only.txt").readText())
            assertEquals("v1-shared", installDir.resolve("sub/shared.txt").readText())
            assertTrue(installDir.resolve("Uninstall.exe").isFile)
            assertTrue(startMenuLnk.isFile, "Start Menu shortcut should be created at $startMenuLnk")
            assertTrue(desktopLnk.isFile, "Desktop shortcut should be created at $desktopLnk")

            // Verify ARP, URL scheme, and FileAssociation in HKCU
            val arpQuery = regQuery(arpRegPath)
            assertTrue(arpQuery.contains("DisplayVersion") && arpQuery.contains("1.0.0"), arpQuery)
            assertTrue(arpQuery.contains("InstallLocation") && arpQuery.contains(installDir.absolutePath), arpQuery)
            val schemeQuery = regQuery(schemeRegPath)
            assertTrue(schemeQuery.contains("URL Protocol"), schemeQuery)
            val extQuery = regQuery(extRegPath)
            assertTrue(extQuery.contains("$identifier.$fileExt"), extQuery)

            // 2. Simulate user state before v2 upgrade: add user file + remove Desktop shortcut
            val userNote = installDir.resolve("user-notes.txt").apply { writeText("DO-NOT-DELETE") }
            assertTrue(desktopLnk.delete(), "Should delete Desktop shortcut to test upgrade preservation")

            // Compile v2 installer
            val v2Generated = NsisScriptGenerator.writeInstallerArtifacts(
                config = NsisInstallerConfig(
                    appName = appName,
                    appVersion = "2.0.0",
                    executableName = "$appName.exe",
                    stagedAppDir = v2Dir,
                    outputInstallerFile = v2Setup,
                    vendor = "JetBrains Compose Test",
                    description = "NSIS Live Sandbox Test",
                    identifier = identifier,
                    upgradeUuid = upgradeUuid,
                    installMode = WindowsInstallMode.PER_USER,
                    installerUi = NsisUiStyle.WIZARD,
                    desktopShortcut = true,
                    urlSchemes = listOf(scheme),
                    fileAssociations = listOf(FileAssociation("application/x-compose-test", fileExt, "Compose Test File")),
                    appDataPaths = listOf(appDataDir.absolutePath),
                    preInstallExitArg = if (hasRealStubExe) "--exit" else "",
                    preUninstallArg = if (hasRealStubExe) "--uninstall" else "",
                    preUninstallRemoveDataArg = if (hasRealStubExe) "--remove-data" else ""
                ),
                scriptDir = tempDir.resolve("v2-nsis")
            )
            runProcess(makensis, listOf("/V3", v2Generated.mainScriptFile.absolutePath), v2Generated.scriptDir)
            assertTrue(v2Setup.isFile)

            // 3. Silent v2 upgrade WITHOUT /D= -> must reuse prior InstallLocation automatically!
            runProcess(v2Setup, listOf("/S"), tempDir)
            assertTrue(installDir.resolve("v2-new.txt").isFile, "v2 must install into existing InstallLocation")
            assertEquals("v2-shared", installDir.resolve("sub/shared.txt").readText())
            assertFalse(installDir.resolve("v1-only.txt").exists(), "Obsolete v1 file must be cleaned up on upgrade")
            assertTrue(userNote.isFile && userNote.readText() == "DO-NOT-DELETE", "User file in INSTDIR must survive upgrade")
            assertTrue(userDataFile.isFile, "User app data must survive silent upgrade")
            assertFalse(desktopLnk.exists(), "Deleted Desktop shortcut must remain absent after upgrade")
            assertTrue(startMenuLnk.isFile, "Existing Start Menu shortcut must remain present after upgrade")
            val arpV2 = regQuery(arpRegPath)
            assertTrue(arpV2.contains("2.0.0"), arpV2)

            // 4. Silent uninstall -> must remove installed files & registry while preserving user-notes.txt & appData
            val uninstaller = installDir.resolve("Uninstall.exe")
            runProcess(uninstaller, listOf("/S", "_?=${installDir.absolutePath}"), tempDir)
            assertFalse(installDir.resolve("$appName.exe").exists(), "App exe must be removed on uninstall")
            assertFalse(installDir.resolve("v2-new.txt").exists(), "Installed v2 file must be removed on uninstall")
            assertFalse(installDir.resolve("sub/shared.txt").exists(), "Installed nested file must be removed on uninstall")
            assertTrue(userNote.isFile && userNote.readText() == "DO-NOT-DELETE", "User file must survive uninstall (no RMDir /r INSTDIR)")
            assertTrue(userDataFile.isFile, "Silent /S uninstall must NEVER delete appDataPaths")
            assertFalse(startMenuLnk.exists(), "Start Menu shortcut must be removed on uninstall")
            assertFalse(regKeyExists(arpRegPath), "ARP key must be removed on uninstall")
            assertFalse(regKeyExists(schemeRegPath), "URL scheme key must be removed on uninstall")
            assertFalse(regKeyExists(extRegPath), "File association ext key must be removed on uninstall")
            assertFalse(regKeyExists(progIdRegPath), "File association ProgId key must be removed on uninstall")
        } finally {
            // Spotless cleanup even on failure
            desktopLnk.delete()
            startMenuLnk.delete()
            regDeleteIgnoreError(arpRegPath)
            regDeleteIgnoreError(schemeRegPath)
            regDeleteIgnoreError(extRegPath)
            regDeleteIgnoreError(progIdRegPath)
        }
    }

    @Test
    fun testLiveMakensisCompilesDualOneClickAndTwoPassSigningScripts() {
        assumeTrue(currentOS == OS.Windows, "Live NSIS compilation test requires Windows")
        val makensis = NsisToolset.findInstalledMakensis()
        assumeTrue(makensis != null, "Live NSIS compilation test requires local makensis.exe")

        val stageDir = tempDir.resolve("stage-modes").apply { mkdirs() }
        stageDir.resolve("Demo.exe").writeText("MZ-DEMO")
        val outDir = tempDir.resolve("out-modes").apply { mkdirs() }

        // 1. DUAL (MultiUser.nsh) + multi-language + WIZARD
        val dualOut = outDir.resolve("DemoDual-Setup.exe")
        val dualGen = NsisScriptGenerator.writeInstallerArtifacts(
            config = NsisInstallerConfig(
                appName = "DemoDual",
                appVersion = "1.0.0",
                executableName = "Demo.exe",
                stagedAppDir = stageDir,
                outputInstallerFile = dualOut,
                installMode = WindowsInstallMode.DUAL,
                installerUi = NsisUiStyle.WIZARD,
                autostartOption = true,
                languages = listOf("English", "German", "Russian")
            ),
            scriptDir = tempDir.resolve("dual-nsis")
        )
        runProcess(makensis!!, listOf("/V3", dualGen.mainScriptFile.absolutePath), dualGen.scriptDir)
        assertTrue(dualOut.isFile && dualOut.length() > 10_000)

        // 2. ONE_CLICK + two-pass signing extraction & prebuilt uninstaller embedding
        val oneClickOut = outDir.resolve("DemoOneClick-Setup.exe")
        val oneClickGen = NsisScriptGenerator.writeInstallerArtifacts(
            config = NsisInstallerConfig(
                appName = "DemoOneClick",
                appVersion = "1.0.0",
                executableName = "Demo.exe",
                stagedAppDir = stageDir,
                outputInstallerFile = oneClickOut,
                installMode = WindowsInstallMode.PER_USER,
                installerUi = NsisUiStyle.ONE_CLICK,
                launchAfterInstall = true
            ),
            scriptDir = tempDir.resolve("oneclick-nsis")
        )
        val extractorExe = outDir.resolve("extract-uninst.exe")
        val extractedUninst = outDir.resolve("Uninstall.exe")
        runProcess(
            makensis,
            listOf(
                "/V3",
                "/DEXTRACT_UNINSTALLER_ONLY",
                "/DUNINSTALLER_EXTRACTOR_OUT=${extractorExe.absolutePath}",
                "/DUNINSTALLER_TARGET=${extractedUninst.absolutePath}",
                oneClickGen.mainScriptFile.absolutePath
            ),
            oneClickGen.scriptDir
        )
        assertTrue(extractorExe.isFile)
        runProcess(extractorExe, emptyList(), outDir)
        assertTrue(extractedUninst.isFile && extractedUninst.length() > 10_000)
        runProcess(
            makensis,
            listOf(
                "/V3",
                "/DPREBUILT_UNINSTALLER=${extractedUninst.absolutePath}",
                "/DOUTPUT=${oneClickOut.absolutePath}",
                oneClickGen.mainScriptFile.absolutePath
            ),
            oneClickGen.scriptDir
        )
        assertTrue(oneClickOut.isFile && oneClickOut.length() > 10_000)
    }

    private fun createTestPng(file: File, width: Int, height: Int, color: Color): File {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.color = color
        g.fillRect(0, 0, width, height)
        g.dispose()
        ImageIO.write(img, "png", file)
        return file
    }

    private fun assertIs24BitBmp(file: File) {
        val bytes = file.readBytes()
        assertTrue(bytes.size > 54, "BMP must include file + DIB headers")
        assertEquals('B'.code.toByte(), bytes[0])
        assertEquals('M'.code.toByte(), bytes[1])
        val bpp = (bytes[28].toInt() and 0xFF) or ((bytes[29].toInt() and 0xFF) shl 8)
        assertEquals(24, bpp, "NSIS bitmap must be 24-bit RGB BMP")
    }

    private fun createHarmlessStubExe(workDir: File, fileName: String): File? {
        val windres = WindowsPeResources.findWindres() ?: return null
        val gcc = windres.parentFile?.resolve("gcc.exe")?.takeIf { it.isFile } ?: return null
        workDir.mkdirs()
        val src = workDir.resolve("stub.c")
        src.writeText("int main(int argc, char **argv) { (void)argc; (void)argv; return 0; }\n")
        val outExe = workDir.resolve(fileName)
        val pb = ProcessBuilder(gcc.absolutePath, src.absolutePath, "-o", outExe.absolutePath)
            .directory(workDir)
            .redirectErrorStream(true)
        val existingPath = System.getenv("PATH").orEmpty()
        pb.environment()["PATH"] = "${gcc.parentFile.absolutePath}${File.pathSeparator}$existingPath"
        val proc = pb.start()
        val ok = proc.waitFor(30, TimeUnit.SECONDS) && proc.exitValue() == 0 && outExe.isFile
        return if (ok) outExe else null
    }

    private fun queryKnownShellFolder(folderName: String): File {
        val proc = ProcessBuilder(
            "powershell.exe", "-NoProfile", "-Command",
            "[Environment]::GetFolderPath('$folderName')"
        ).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText().trim()
        assertTrue(proc.waitFor(15, TimeUnit.SECONDS) && proc.exitValue() == 0 && output.isNotEmpty(), output)
        return File(output)
    }

    private fun runProcess(exe: File, args: List<String>, workDir: File) {
        val proc = ProcessBuilder(listOf(exe.absolutePath) + args)
            .directory(workDir)
            .redirectErrorStream(true)
            .start()
        val output = ByteArrayOutputStream()
        proc.inputStream.copyTo(output)
        assertTrue(proc.waitFor(60, TimeUnit.SECONDS), "Process timed out: $exe $args")
        val exitCode = proc.exitValue()
        assertEquals(
            0,
            exitCode,
            "Process failed (exit=$exitCode): $exe $args\n${output.toString(Charsets.UTF_8.name())}"
        )
    }

    private fun regQuery(keyPath: String): String {
        val proc = ProcessBuilder("reg.exe", "query", keyPath, "/reg:64")
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText()
        assertTrue(proc.waitFor(15, TimeUnit.SECONDS) && proc.exitValue() == 0, "reg query failed for $keyPath:\n$out")
        return out
    }

    private fun regKeyExists(keyPath: String): Boolean {
        val proc = ProcessBuilder("reg.exe", "query", keyPath, "/reg:64")
            .redirectErrorStream(true)
            .start()
        proc.inputStream.readBytes()
        return proc.waitFor(15, TimeUnit.SECONDS) && proc.exitValue() == 0
    }

    private fun regDeleteIgnoreError(keyPath: String) {
        try {
            val proc = ProcessBuilder("reg.exe", "delete", keyPath, "/f", "/reg:64")
                .redirectErrorStream(true)
                .start()
            proc.inputStream.readBytes()
            proc.waitFor(10, TimeUnit.SECONDS)
        } catch (_: Exception) {
            // Best-effort cleanup
        }
    }
}
