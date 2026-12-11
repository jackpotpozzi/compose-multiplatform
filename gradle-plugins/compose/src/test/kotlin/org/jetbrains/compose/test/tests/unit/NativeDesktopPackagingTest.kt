/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.test.tests.unit

import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.compose.ComposeExtension
import org.jetbrains.compose.desktop.NativeDesktopExtension
import org.jetbrains.compose.desktop.PackageNativeLinuxAppDirTask
import org.jetbrains.compose.desktop.PackageNativeWindowsTask
import org.jetbrains.compose.desktop.generateLinuxAppRunScript
import org.jetbrains.compose.desktop.generateLinuxDesktopEntry
import org.jetbrains.compose.desktop.generateWindowsUrlSchemeRegistrationScript
import org.jetbrains.compose.desktop.generateWindowsUrlSchemesMetadata
import org.jetbrains.compose.desktop.isLinuxSharedLibrary
import org.jetbrains.compose.desktop.isWindowsRuntimeFile
import org.jetbrains.compose.desktop.normalizeUrlSchemes
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class NativeDesktopPackagingTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun testNativeDesktopExtensionDefaultsAndConfiguration() {
        val project = ProjectBuilder.builder()
            .withName("BeatON")
            .withProjectDir(tempDir)
            .build()
        project.version = "2.4.1"
        project.pluginManager.apply("org.jetbrains.compose")

        val composeExt = project.extensions.getByType(ComposeExtension::class.java)
        val nativeDesktop = composeExt.extensions.getByName("nativeDesktop") as NativeDesktopExtension
        assertNotNull(nativeDesktop)

        assertEquals("BeatON", nativeDesktop.appName.get())
        assertEquals("2.4.1", nativeDesktop.appVersion.get())
        assertEquals(listOf("Utility"), nativeDesktop.desktopCategories.get())
        assertEquals(emptyList<String>(), nativeDesktop.urlSchemes.get())
        assertTrue(nativeDesktop.outputDir.get().asFile.endsWith(File("build/compose/native-dist")))

        val winIcon = tempDir.resolve("icons/app.ico")
        val linuxIcon = tempDir.resolve("icons/app.png")
        nativeDesktop.appName.set("BeatONDesktop")
        nativeDesktop.appVersion.set("3.0.0")
        nativeDesktop.iconWindows.set(winIcon)
        nativeDesktop.iconLinux.set(linuxIcon)
        nativeDesktop.urlSchemes.set(listOf("beaton", "beaton-auth"))
        nativeDesktop.desktopCategories.set(listOf("AudioVideo", "Audio"))
        nativeDesktop.description.set("BeatON Native Player")

        assertEquals("BeatONDesktop", nativeDesktop.appName.get())
        assertEquals("3.0.0", nativeDesktop.appVersion.get())
        assertEquals(winIcon.canonicalFile, nativeDesktop.iconWindows.get().asFile.canonicalFile)
        assertEquals(linuxIcon.canonicalFile, nativeDesktop.iconLinux.get().asFile.canonicalFile)
        assertEquals(listOf("beaton", "beaton-auth"), nativeDesktop.urlSchemes.get())
        assertEquals(listOf("AudioVideo", "Audio"), nativeDesktop.desktopCategories.get())
        assertEquals("BeatON Native Player", nativeDesktop.description.get())
    }

    @Test
    fun testUrlSchemeNormalizationAndRuntimeMatchers() {
        assertEquals(
            listOf("beaton", "myapp", "oauth-cb"),
            normalizeUrlSchemes(listOf(" BeatON:// ", "beaton", "MyApp:", "oauth-cb://", "   ", ""))
        )

        assertTrue(isWindowsRuntimeFile("skiko-native-windows-x64.dll"))
        assertTrue(isWindowsRuntimeFile("LIBVLC.DLL"))
        assertTrue(isWindowsRuntimeFile("icudtl.dat"))
        assertFalse(isWindowsRuntimeFile("app.exe"))
        assertFalse(isWindowsRuntimeFile("libvlc.so"))

        assertTrue(isLinuxSharedLibrary("libvlc.so"))
        assertTrue(isLinuxSharedLibrary("libvlccore.so.9"))
        assertFalse(isLinuxSharedLibrary("app.kexe"))
        assertFalse(isLinuxSharedLibrary("libvlc.dll"))
    }

    @Test
    fun testLinuxDesktopEntryAndAppRunGeneration() {
        val desktopWithSchemes = generateLinuxDesktopEntry(
            appName = "BeatON",
            appVersion = "1.5.0",
            iconName = "BeatON",
            categories = listOf("AudioVideo", "Audio;"),
            urlSchemes = listOf("beaton", "beaton-dev://"),
            description = "Native music studio"
        )
        assertFalse(desktopWithSchemes.contains("\r"), ".desktop must use LF line endings")
        assertTrue(desktopWithSchemes.contains("[Desktop Entry]\n"))
        assertTrue(desktopWithSchemes.contains("Type=Application\n"))
        assertTrue(desktopWithSchemes.contains("Name=BeatON\n"))
        assertTrue(desktopWithSchemes.contains("Comment=Native music studio\n"))
        assertTrue(desktopWithSchemes.contains("Exec=BeatON %u\n"))
        assertTrue(desktopWithSchemes.contains("Icon=BeatON\n"))
        assertTrue(desktopWithSchemes.contains("Categories=AudioVideo;Audio;\n"))
        assertTrue(desktopWithSchemes.contains("MimeType=x-scheme-handler/beaton;x-scheme-handler/beaton-dev;\n"))
        assertTrue(desktopWithSchemes.contains("Terminal=false\n"))
        assertTrue(desktopWithSchemes.contains("X-AppImage-Version=1.5.0\n"))

        val desktopMinimal = generateLinuxDesktopEntry(
            appName = "My App",
            appVersion = "0.1.0",
            iconName = null,
            categories = emptyList(),
            urlSchemes = emptyList()
        )
        assertTrue(desktopMinimal.contains("Exec=\"My App\"\n"))
        assertFalse(desktopMinimal.contains("Icon="))
        assertFalse(desktopMinimal.contains("MimeType="))
        assertTrue(desktopMinimal.contains("Categories=Utility;\n"))

        val appRun = generateLinuxAppRunScript("BeatON")
        assertFalse(appRun.contains("\r"), "AppRun must use LF line endings")
        assertTrue(appRun.startsWith("#!/usr/bin/env sh\n"))
        assertTrue(appRun.contains("export LD_LIBRARY_PATH=\"\$HERE/usr/lib:\$HERE/usr/bin\${LD_LIBRARY_PATH:+:\$LD_LIBRARY_PATH}\"\n"))
        assertTrue(appRun.contains("exec \"\$HERE/usr/bin/BeatON\" \"\$@\"\n"))
    }

    @Test
    fun testWindowsUrlSchemeMetadataAndScriptGeneration() {
        val metadata = generateWindowsUrlSchemesMetadata(
            appName = "BeatON",
            appVersion = "1.2.3",
            executableName = "BeatON.exe",
            iconFileName = "BeatON.ico",
            description = "BeatON App",
            urlSchemes = listOf("beaton", "beaton-login")
        )
        assertTrue(metadata.contains("app.name=BeatON\n"))
        assertTrue(metadata.contains("app.version=1.2.3\n"))
        assertTrue(metadata.contains("app.executable=BeatON.exe\n"))
        assertTrue(metadata.contains("app.icon=BeatON.ico\n"))
        assertTrue(metadata.contains("app.description=BeatON App\n"))
        assertTrue(metadata.contains("app.urlSchemes=beaton,beaton-login\n"))

        val script = generateWindowsUrlSchemeRegistrationScript(
            appName = "BeatON",
            executableName = "BeatON.exe",
            iconFileName = "BeatON.ico",
            urlSchemes = listOf("beaton")
        )
        assertTrue(script.contains("\$exePath = Join-Path \$PSScriptRoot 'BeatON.exe'"))
        assertTrue(script.contains("\$iconPath = Join-Path \$PSScriptRoot 'BeatON.ico'"))
        assertTrue(script.contains("\$schemes = @('beaton')"))
        assertTrue(script.contains("HKCU:\\Software\\Classes\\\$scheme"))
        assertTrue(script.contains("URL Protocol"))
    }

    @Test
    fun testPackageNativeWindowsTaskAssembly() {
        val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
        val task = project.tasks.register("testWinPkg", PackageNativeWindowsTask::class.java).get()

        val binDir = tempDir.resolve("bin/mingwX64/releaseExecutable").apply { mkdirs() }
        val exe = binDir.resolve("app.exe").apply { writeText("MZ-EXE") }
        binDir.resolve("skiko-native-windows-x64.dll").writeText("SKIKO-DLL")
        binDir.resolve("icudtl.dat").writeText("ICU-DATA")
        val resDir = binDir.resolve("compose-resources/composeResources/demo/files").apply { mkdirs() }
        resDir.resolve("theme.json").writeText("""{"dark":true}""")

        val extraDir = tempDir.resolve("extra-win").apply { mkdirs() }
        extraDir.resolve("libvlc.dll").writeText("VLC-DLL")
        extraDir.resolve("plugins/access").apply { mkdirs() }.resolve("libfile_plugin.dll").writeText("VLC-PLUGIN")
        val extraLooseDll = tempDir.resolve("cef_helper.dll").apply { writeText("CEF-DLL") }
        val icon = tempDir.resolve("beaton.ico").apply { writeText("ICO-BYTES") }

        val destDir = tempDir.resolve("build/compose/native-dist/windows-release/BeatON")

        task.appName.set("BeatON")
        task.appVersion.set("1.4.0")
        task.executable.set(exe)
        task.binaryOutputDirectory.set(binDir)
        task.stagedComposeResourcesDirectory.set(binDir.resolve("compose-resources"))
        task.extraNativeResources.from(extraDir, extraLooseDll)
        task.iconFile.set(icon)
        task.urlSchemes.set(listOf("beaton"))
        task.destinationDir.set(destDir)

        task.packageWindows()

        assertEquals("MZ-EXE", destDir.resolve("BeatON.exe").readText())
        assertEquals("SKIKO-DLL", destDir.resolve("skiko-native-windows-x64.dll").readText())
        assertEquals("ICU-DATA", destDir.resolve("icudtl.dat").readText())
        assertEquals("""{"dark":true}""", destDir.resolve("compose-resources/composeResources/demo/files/theme.json").readText())
        assertEquals("VLC-DLL", destDir.resolve("libvlc.dll").readText())
        assertEquals("VLC-PLUGIN", destDir.resolve("plugins/access/libfile_plugin.dll").readText())
        assertEquals("CEF-DLL", destDir.resolve("cef_helper.dll").readText())
        assertEquals("ICO-BYTES", destDir.resolve("BeatON.ico").readText())
        assertTrue(destDir.resolve("url-schemes.properties").readText().contains("app.urlSchemes=beaton"))
        assertTrue(destDir.resolve("register-url-schemes.ps1").readText().contains("HKCU:\\Software\\Classes"))
    }

    @Test
    fun testPackageNativeLinuxAppDirTaskAssembly() {
        val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
        val task = project.tasks.register("testLinuxPkg", PackageNativeLinuxAppDirTask::class.java).get()

        val binDir = tempDir.resolve("bin/linuxX64/releaseExecutable").apply { mkdirs() }
        val exe = binDir.resolve("app.kexe").apply { writeText("ELF-BIN") }
        binDir.resolve("libskiko-linux.so").writeText("SKIKO-SO")
        val resDir = binDir.resolve("compose-resources/composeResources/demo/files").apply { mkdirs() }
        resDir.resolve("strings.txt").writeText("hello-linux")

        val extraLibDir = tempDir.resolve("extra-linux").apply { mkdirs() }
        extraLibDir.resolve("libvlc.so.5").writeText("VLC-SO")
        extraLibDir.resolve("vlc/plugins").apply { mkdirs() }.resolve("libaudio_plugin.so").writeText("VLC-AUDIO-SO")
        val extraLooseSo = tempDir.resolve("libcef.so").apply { writeText("CEF-SO") }
        val icon = tempDir.resolve("beaton.png").apply { writeText("PNG-BYTES") }

        val destDir = tempDir.resolve("build/compose/native-dist/linux-release/BeatON.AppDir")

        task.appName.set("BeatON")
        task.appVersion.set("1.4.0")
        task.executable.set(exe)
        task.binaryOutputDirectory.set(binDir)
        task.stagedComposeResourcesDirectory.set(binDir.resolve("compose-resources"))
        task.extraNativeResources.from(extraLibDir, extraLooseSo)
        task.iconFile.set(icon)
        task.urlSchemes.set(listOf("beaton"))
        task.desktopCategories.set(listOf("AudioVideo", "Audio"))
        task.destinationDir.set(destDir)

        task.packageLinux()

        val stagedExe = destDir.resolve("usr/bin/BeatON")
        assertEquals("ELF-BIN", stagedExe.readText())
        assertTrue(stagedExe.canExecute())
        assertEquals("hello-linux", destDir.resolve("usr/bin/compose-resources/composeResources/demo/files/strings.txt").readText())
        assertEquals("SKIKO-SO", destDir.resolve("usr/lib/libskiko-linux.so").readText())
        assertEquals("VLC-SO", destDir.resolve("usr/lib/libvlc.so.5").readText())
        assertEquals("VLC-AUDIO-SO", destDir.resolve("usr/lib/vlc/plugins/libaudio_plugin.so").readText())
        assertEquals("CEF-SO", destDir.resolve("usr/lib/libcef.so").readText())
        assertEquals("PNG-BYTES", destDir.resolve("BeatON.png").readText())

        val desktopText = destDir.resolve("BeatON.desktop").readText()
        assertTrue(desktopText.contains("Name=BeatON\n"))
        assertTrue(desktopText.contains("Exec=BeatON %u\n"))
        assertTrue(desktopText.contains("Icon=BeatON\n"))
        assertTrue(desktopText.contains("Categories=AudioVideo;Audio;\n"))
        assertTrue(desktopText.contains("MimeType=x-scheme-handler/beaton;\n"))

        val appRun = destDir.resolve("AppRun")
        assertTrue(appRun.isFile)
        assertTrue(appRun.canExecute())
        val appRunText = appRun.readText()
        assertTrue(appRunText.contains("LD_LIBRARY_PATH="))
        assertTrue(appRunText.contains("usr/lib"))
        assertTrue(appRunText.contains("exec \"\$HERE/usr/bin/BeatON\" \"\$@\""))
    }
}
