/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.test.tests.unit

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.jetbrains.compose.ComposeBuildConfig
import org.jetbrains.compose.desktop.application.internal.nsis.NsisToolset
import org.jetbrains.compose.desktop.application.internal.nsis.UTF8_BOM
import org.jetbrains.compose.internal.utils.OS
import org.jetbrains.compose.internal.utils.currentOS
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile

class NativeDesktopPackagingTestKitTest {
    @TempDir
    lateinit var projectDir: File

    private val kotlinVersion: String
        get() = System.getProperty("compose.tests.kotlin.version", "2.4.20")

    private val composePluginVersion: String
        get() = System.getProperty(
            "compose.tests.compose.gradle.plugin.version",
            ComposeBuildConfig.composeGradlePluginVersion
        )

    @Test
    fun testWindowsAndLinuxPackagingEndToEnd() {
        val skikoFallbackDir = projectDir.resolve("fake-skiko-runtime").apply { mkdirs() }
        skikoFallbackDir.resolve("skiko-native-windows-x64.dll").writeText("REAL-STAGED-SKIKO-DLL")
        skikoFallbackDir.resolve("icudtl.dat").writeText("REAL-STAGED-ICUDTL")

        val icoFile = projectDir.resolve("icons/beaton.ico")
        WindowsPeResourcesTest.writeMinimalValidIco(icoFile)
        projectDir.resolve("icons/beaton.png").writeText("LINUX-PNG-DATA")

        val extraWinDir = projectDir.resolve("native-extra/windows").apply { mkdirs() }
        extraWinDir.resolve("libvlc.dll").writeText("WIN-LIBVLC")
        extraWinDir.resolve("plugins/demux").apply { mkdirs() }.resolve("libmp4_plugin.dll").writeText("WIN-MP4-PLUGIN")
        projectDir.resolve("native-extra/cef-win.dll").writeText("WIN-CEF")

        val extraLinuxDir = projectDir.resolve("native-extra/linux").apply { mkdirs() }
        extraLinuxDir.resolve("libvlc.so.5").writeText("LINUX-LIBVLC")
        extraLinuxDir.resolve("vlc/plugins").apply { mkdirs() }.resolve("libmp4_plugin.so").writeText("LINUX-MP4-PLUGIN")
        projectDir.resolve("native-extra/libcef.so").writeText("LINUX-CEF")

        projectDir.resolve("src/commonMain/kotlin")
            .apply { mkdirs() }
            .resolve("Main.kt")
            .writeText("fun main() {}\n")

        projectDir.resolve("src/commonMain/resources/composeResources/beaton/files")
            .apply { mkdirs() }
            .resolve("config.json")
            .writeText("""{"app":"BeatON"}""")

        projectDir.resolve("settings.gradle.kts").writeText(
            """
            rootProject.name = "beaton-sample"
            pluginManagement {
                repositories {
                    mavenLocal()
                    gradlePluginPortal()
                    mavenCentral()
                    google()
                }
                plugins {
                    id("org.jetbrains.kotlin.multiplatform") version "$kotlinVersion"
                    id("org.jetbrains.kotlin.plugin.compose") version "$kotlinVersion"
                    id("org.jetbrains.compose") version "$composePluginVersion"
                }
            }
            dependencyResolutionManagement {
                repositories {
                    mavenLocal()
                    mavenCentral()
                    google()
                }
            }
            """.trimIndent()
        )

        projectDir.resolve("gradle.properties").writeText(
            """
            org.gradle.configuration-cache=true
            kotlin.mpp.enableCInteropCommonization=false
            kotlin.native.ignoreDisabledTargets=true
            """.trimIndent()
        )

        projectDir.resolve("build.gradle.kts").writeText(
            """
            import org.jetbrains.kotlin.gradle.tasks.KotlinNativeCompile
            import org.jetbrains.kotlin.gradle.tasks.KotlinNativeLink

            plugins {
                id("org.jetbrains.kotlin.multiplatform")
                id("org.jetbrains.kotlin.plugin.compose")
                id("org.jetbrains.compose")
            }

            version = "1.2.3"

            kotlin {
                mingwX64 {
                    binaries {
                        executable()
                    }
                }
                linuxX64 {
                    binaries {
                        executable()
                    }
                }
            }

            compose.nativeDesktop {
                appName.set("BeatON")
                appVersion.set("2.0.1")
                iconWindows.set(layout.projectDirectory.file("icons/beaton.ico"))
                iconLinux.set(layout.projectDirectory.file("icons/beaton.png"))
                urlSchemes.set(listOf("beaton", "beaton-oauth"))
                extraNativeResourcesWindows.from(
                    layout.projectDirectory.dir("native-extra/windows"),
                    layout.projectDirectory.file("native-extra/cef-win.dll")
                )
                extraNativeResourcesLinux.from(
                    layout.projectDirectory.dir("native-extra/linux"),
                    layout.projectDirectory.file("native-extra/libcef.so")
                )
                desktopCategories.set(listOf("AudioVideo", "Audio"))
                description.set("BeatON Native Desktop")
            }

            // Stub K/N compiler and linker actions so TestKit exercises real Compose packaging &
            // resource/runtime staging tasks across both mingwX64 and linuxX64 without invoking LLVM.
            tasks.withType<KotlinNativeCompile>().configureEach {
                setOnlyIf { true }
                actions.clear()
                val klibOutput = outputFile
                doLast {
                    val target = klibOutput.get()
                    target.parentFile.mkdirs()
                    if (!target.exists()) {
                        target.writeText("DUMMY-KLIB")
                    }
                }
            }
            tasks.withType<KotlinNativeLink>().configureEach {
                setOnlyIf { true }
                actions.clear()
                val outFile = binary.outputFile
                val marker = "FAKE-BINARY-${'$'}{binary.target.name}-${'$'}{binary.buildType.name}"
                doLast {
                    outFile.parentFile.mkdirs()
                    outFile.writeText(marker)
                }
            }

            tasks.register("verifyNativeDesktopTaskWiring") {
                val expectedDeps = mapOf(
                    "packageNativeDebugWindows" to setOf(
                        "linkDebugExecutableMingwX64",
                        "copyComposeResourcesForMingwX64DebugExecutable",
                        "stageSkikoNativeRuntimeForMingwX64DebugExecutable"
                    ),
                    "packageNativeReleaseWindows" to setOf(
                        "linkReleaseExecutableMingwX64",
                        "copyComposeResourcesForMingwX64ReleaseExecutable",
                        "stageSkikoNativeRuntimeForMingwX64ReleaseExecutable"
                    ),
                    "packageNativeZipReleaseWindows" to setOf("packageNativeReleaseWindows"),
                    "generateNativeNsisScriptReleaseWindows" to setOf("packageNativeReleaseWindows"),
                    "packageNativeNsisReleaseWindows" to setOf(
                        "generateNativeNsisScriptReleaseWindows",
                        "packageNativeReleaseWindows"
                    ),
                    "packageNativeDebugLinux" to setOf(
                        "linkDebugExecutableLinuxX64",
                        "copyComposeResourcesForLinuxX64DebugExecutable"
                    ),
                    "packageNativeReleaseLinux" to setOf(
                        "linkReleaseExecutableLinuxX64",
                        "copyComposeResourcesForLinuxX64ReleaseExecutable"
                    ),
                    "packageNativeTarReleaseLinux" to setOf("packageNativeReleaseLinux"),
                    "packageNativeAppImageReleaseLinux" to setOf("packageNativeReleaseLinux")
                )
                val resolvedDeps = expectedDeps.keys.associateWith { taskName ->
                    val t = tasks.getByName(taskName)
                    t.taskDependencies.getDependencies(t).map { it.name }.toSet()
                }
                doLast {
                    for ((taskName, required) in expectedDeps) {
                        val actual = resolvedDeps.getValue(taskName)
                        val missing = required - actual
                        check(missing.isEmpty()) {
                            "Task ${'$'}taskName is missing expected dependencies ${'$'}missing (actual=${'$'}actual)"
                        }
                    }
                    println("NATIVE_DESKTOP_TASK_WIRING_OK")
                }
            }
            """.trimIndent()
        )

        val env = HashMap(System.getenv()).apply {
            put("SKIKO_NATIVE_WIN_RUNTIME_DIR", skikoFallbackDir.absolutePath)
        }

        // 1. Verify task registration and wiring
        val wiringResult = GradleRunner.create()
            .withProjectDir(projectDir)
            .withEnvironment(env)
            .withArguments("verifyNativeDesktopTaskWiring", "--stacktrace")
            .forwardOutput()
            .build()
        assertEquals(TaskOutcome.SUCCESS, wiringResult.task(":verifyNativeDesktopTaskWiring")?.outcome)
        assertTrue(wiringResult.output.contains("NATIVE_DESKTOP_TASK_WIRING_OK"))

        // 2. Run Windows & Linux debug + release packaging, zip/tar archives, and NSIS generation (+ compile when makensis available)
        val hasLocalMakensis = currentOS == OS.Windows && NsisToolset.findInstalledMakensis() != null
        val requestedTasks = mutableListOf(
            "packageNativeDebugWindows",
            "packageNativeZipReleaseWindows",
            "generateNativeNsisScriptReleaseWindows",
            "packageNativeDebugLinux",
            "packageNativeTarReleaseLinux"
        ).apply {
            if (hasLocalMakensis) {
                add("packageNativeNsisReleaseWindows")
            }
        }
        val buildResult = GradleRunner.create()
            .withProjectDir(projectDir)
            .withEnvironment(env)
            .withArguments(requestedTasks + listOf("--configuration-cache", "--stacktrace"))
            .forwardOutput()
            .build()

        val expectedExecutedTasks = mutableListOf(
            ":copyComposeResourcesForMingwX64DebugExecutable",
            ":stageSkikoNativeRuntimeForMingwX64DebugExecutable",
            ":linkDebugExecutableMingwX64",
            ":packageNativeDebugWindows",
            ":copyComposeResourcesForMingwX64ReleaseExecutable",
            ":stageSkikoNativeRuntimeForMingwX64ReleaseExecutable",
            ":linkReleaseExecutableMingwX64",
            ":packageNativeReleaseWindows",
            ":packageNativeZipReleaseWindows",
            ":generateNativeNsisScriptReleaseWindows",
            ":copyComposeResourcesForLinuxX64DebugExecutable",
            ":linkDebugExecutableLinuxX64",
            ":packageNativeDebugLinux",
            ":copyComposeResourcesForLinuxX64ReleaseExecutable",
            ":linkReleaseExecutableLinuxX64",
            ":packageNativeReleaseLinux",
            ":packageNativeTarReleaseLinux"
        ).apply {
            if (currentOS == OS.Windows) {
                add(":compileNativeWindowsResourcesDebug")
                add(":compileNativeWindowsResourcesRelease")
            }
            if (hasLocalMakensis) {
                add(":packageNativeNsisReleaseWindows")
            }
        }
        expectedExecutedTasks.forEach { taskPath ->
            val outcome = buildResult.task(taskPath)?.outcome
            assertNotNull(outcome, "Expected task $taskPath to execute")
            assertTrue(
                outcome == TaskOutcome.SUCCESS || outcome == TaskOutcome.UP_TO_DATE,
                "Expected $taskPath to succeed, got $outcome"
            )
        }

        // 3. Verify Windows debug & release bundle directories
        val winDebugDir = projectDir.resolve("build/compose/native-dist/windows-debug/BeatON")
        assertEquals("FAKE-BINARY-mingwX64-DEBUG", winDebugDir.resolve("BeatON.exe").readText())
        assertEquals("REAL-STAGED-SKIKO-DLL", winDebugDir.resolve("skiko-native-windows-x64.dll").readText())
        assertEquals("REAL-STAGED-ICUDTL", winDebugDir.resolve("icudtl.dat").readText())

        val winReleaseDir = projectDir.resolve("build/compose/native-dist/windows-release/BeatON")
        assertEquals("FAKE-BINARY-mingwX64-RELEASE", winReleaseDir.resolve("BeatON.exe").readText())
        assertEquals("REAL-STAGED-SKIKO-DLL", winReleaseDir.resolve("skiko-native-windows-x64.dll").readText())
        assertEquals("REAL-STAGED-ICUDTL", winReleaseDir.resolve("icudtl.dat").readText())
        assertEquals(
            """{"app":"BeatON"}""",
            winReleaseDir.resolve("compose-resources/composeResources/beaton/files/config.json").readText()
        )
        assertEquals("WIN-LIBVLC", winReleaseDir.resolve("libvlc.dll").readText())
        assertEquals("WIN-MP4-PLUGIN", winReleaseDir.resolve("plugins/demux/libmp4_plugin.dll").readText())
        assertEquals("WIN-CEF", winReleaseDir.resolve("cef-win.dll").readText())
        assertArrayEquals(icoFile.readBytes(), winReleaseDir.resolve("BeatON.ico").readBytes())
        assertTrue(winReleaseDir.resolve("url-schemes.properties").readText().contains("app.urlSchemes=beaton,beaton-oauth"))
        assertTrue(winReleaseDir.resolve("register-url-schemes.ps1").readText().contains("'beaton', 'beaton-oauth'"))

        // Verify generated NSIS script and (when makensis is present) compiled Setup .exe
        val generatedNsi = projectDir.resolve("build/compose/tmp/nsis/generateNativeNsisScriptReleaseWindows/installer.nsi")
        assertTrue(generatedNsi.isFile, "Expected generated installer.nsi")
        assertTrue(generatedNsi.readText(Charsets.UTF_8).startsWith(UTF8_BOM))
        if (hasLocalMakensis) {
            val setupExe = projectDir.resolve("build/compose/native-dist/windows-release/BeatON-2.0.1-Setup-x64.exe")
            assertTrue(setupExe.isFile && setupExe.length() > 10_000, "Expected compiled NSIS Setup exe at $setupExe")
        }

        // 4. Verify Windows release ZIP archive contents
        val winZip = projectDir.resolve("build/compose/native-dist/windows-release/BeatON-2.0.1-windows-x64.zip")
        assertTrue(winZip.isFile, "Expected Windows release zip at ${winZip.absolutePath}")
        ZipFile(winZip).use { zip ->
            val entryNames = zip.entries().toList().filterNot { it.isDirectory }.map { it.name }.toSet()
            assertTrue("BeatON/BeatON.exe" in entryNames, "Zip entries: $entryNames")
            assertTrue("BeatON/skiko-native-windows-x64.dll" in entryNames)
            assertTrue("BeatON/icudtl.dat" in entryNames)
            assertTrue("BeatON/compose-resources/composeResources/beaton/files/config.json" in entryNames)
            assertTrue("BeatON/libvlc.dll" in entryNames)
            assertTrue("BeatON/plugins/demux/libmp4_plugin.dll" in entryNames)
            assertTrue("BeatON/cef-win.dll" in entryNames)
            assertTrue("BeatON/BeatON.ico" in entryNames)
            assertTrue("BeatON/url-schemes.properties" in entryNames)
            assertTrue("BeatON/register-url-schemes.ps1" in entryNames)
        }

        // 5. Verify Linux debug & release AppDir directories
        val linuxDebugDir = projectDir.resolve("build/compose/native-dist/linux-debug/BeatON.AppDir")
        assertEquals("FAKE-BINARY-linuxX64-DEBUG", linuxDebugDir.resolve("usr/bin/BeatON").readText())

        val linuxReleaseDir = projectDir.resolve("build/compose/native-dist/linux-release/BeatON.AppDir")
        assertEquals("FAKE-BINARY-linuxX64-RELEASE", linuxReleaseDir.resolve("usr/bin/BeatON").readText())
        assertEquals(
            """{"app":"BeatON"}""",
            linuxReleaseDir.resolve("usr/bin/compose-resources/composeResources/beaton/files/config.json").readText()
        )
        assertEquals("LINUX-LIBVLC", linuxReleaseDir.resolve("usr/lib/libvlc.so.5").readText())
        assertEquals("LINUX-MP4-PLUGIN", linuxReleaseDir.resolve("usr/lib/vlc/plugins/libmp4_plugin.so").readText())
        assertEquals("LINUX-CEF", linuxReleaseDir.resolve("usr/lib/libcef.so").readText())
        assertEquals("LINUX-PNG-DATA", linuxReleaseDir.resolve("BeatON.png").readText())
        assertEquals("LINUX-PNG-DATA", linuxReleaseDir.resolve(".DirIcon").readText())

        val desktopText = linuxReleaseDir.resolve("BeatON.desktop").readText()
        assertTrue(desktopText.contains("Name=BeatON\n"))
        assertTrue(desktopText.contains("Comment=BeatON Native Desktop\n"))
        assertTrue(desktopText.contains("Exec=BeatON %u\n"))
        assertTrue(desktopText.contains("Icon=BeatON\n"))
        assertTrue(desktopText.contains("Categories=AudioVideo;Audio;\n"))
        assertTrue(desktopText.contains("MimeType=x-scheme-handler/beaton;x-scheme-handler/beaton-oauth;\n"))
        assertTrue(desktopText.contains("X-AppImage-Version=2.0.1\n"))

        val appRunText = linuxReleaseDir.resolve("AppRun").readText()
        assertTrue(appRunText.startsWith("#!/usr/bin/env sh\n"))
        assertTrue(appRunText.contains("export APPDIR=\"\$HERE\"\n"))
        assertTrue(appRunText.contains("LD_LIBRARY_PATH="))
        assertTrue(appRunText.contains("exec \"\$HERE/usr/bin/BeatON\" \"\$@\""))

        // 6. Verify Linux release tar.gz archive contents AND POSIX executable permissions (0755)
        val linuxTar = projectDir.resolve("build/compose/native-dist/linux-release/BeatON-2.0.1-linux-x64.tar.gz")
        assertTrue(linuxTar.isFile, "Expected Linux release tarball at ${linuxTar.absolutePath}")
        val tarEntries = readTarGzEntries(linuxTar)
        assertTrue("BeatON.AppDir/AppRun" in tarEntries, "Tar entries: ${tarEntries.keys}")
        assertTrue("BeatON.AppDir/BeatON.desktop" in tarEntries)
        assertTrue("BeatON.AppDir/BeatON.png" in tarEntries)
        assertTrue("BeatON.AppDir/usr/bin/BeatON" in tarEntries)
        assertTrue("BeatON.AppDir/usr/bin/compose-resources/composeResources/beaton/files/config.json" in tarEntries)
        assertTrue("BeatON.AppDir/usr/lib/libvlc.so.5" in tarEntries)
        assertTrue("BeatON.AppDir/usr/lib/vlc/plugins/libmp4_plugin.so" in tarEntries)
        assertTrue("BeatON.AppDir/usr/lib/libcef.so" in tarEntries)

        val appRunMode = tarEntries.getValue("BeatON.AppDir/AppRun").mode and 0b111_111_111
        val binMode = tarEntries.getValue("BeatON.AppDir/usr/bin/BeatON").mode and 0b111_111_111
        assertEquals(0b111_101_101, appRunMode, "AppRun must have POSIX mode 0755 in tar.gz")
        assertEquals(0b111_101_101, binMode, "usr/bin/BeatON must have POSIX mode 0755 in tar.gz")

        // 7. Re-run the exact same task set with configuration cache to verify cache reuse and UP-TO-DATE
        val cachedResult = GradleRunner.create()
            .withProjectDir(projectDir)
            .withEnvironment(env)
            .withArguments(requestedTasks + listOf("--configuration-cache", "--stacktrace"))
            .forwardOutput()
            .build()
        assertTrue(
            cachedResult.output.contains("Reusing configuration cache."),
            "Expected Gradle configuration cache reuse on second run"
        )
        assertEquals(TaskOutcome.UP_TO_DATE, cachedResult.task(":packageNativeReleaseWindows")?.outcome)
        assertEquals(TaskOutcome.UP_TO_DATE, cachedResult.task(":packageNativeZipReleaseWindows")?.outcome)
        assertEquals(TaskOutcome.UP_TO_DATE, cachedResult.task(":generateNativeNsisScriptReleaseWindows")?.outcome)
        if (hasLocalMakensis) {
            assertEquals(TaskOutcome.UP_TO_DATE, cachedResult.task(":packageNativeNsisReleaseWindows")?.outcome)
        }
        assertEquals(TaskOutcome.UP_TO_DATE, cachedResult.task(":packageNativeReleaseLinux")?.outcome)
        assertEquals(TaskOutcome.UP_TO_DATE, cachedResult.task(":packageNativeTarReleaseLinux")?.outcome)
    }

    private data class TarEntryInfo(val mode: Int, val content: ByteArray)

    private fun readTarGzEntries(tarGzFile: File): Map<String, TarEntryInfo> {
        val result = LinkedHashMap<String, TarEntryInfo>()
        GZIPInputStream(tarGzFile.inputStream().buffered()).use { gzis ->
            val header = ByteArray(512)
            var pendingLongName: String? = null
            while (true) {
                val read = readFully(gzis, header)
                if (read < 512 || header.all { it == 0.toByte() }) break

                val rawName = extractAscii(header, 0, 100)
                val prefix = extractAscii(header, 345, 155)
                val fullName = pendingLongName ?: if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
                pendingLongName = null

                val modeStr = extractAscii(header, 100, 8).trim()
                val mode = if (modeStr.isEmpty()) 0 else modeStr.toInt(8)
                val sizeStr = extractAscii(header, 124, 12).trim()
                val size = if (sizeStr.isEmpty()) 0L else sizeStr.toLong(8)
                val typeFlag = header[156].toInt().toChar()

                val content = ByteArrayOutputStream()
                var remaining = size
                val buf = ByteArray(4096)
                while (remaining > 0) {
                    val toRead = minOf(remaining, buf.size.toLong()).toInt()
                    val n = gzis.read(buf, 0, toRead)
                    if (n <= 0) break
                    content.write(buf, 0, n)
                    remaining -= n
                }
                val pad = ((512 - (size % 512)) % 512).toInt()
                if (pad > 0) {
                    readFully(gzis, ByteArray(pad))
                }

                when (typeFlag) {
                    'L' -> {
                        pendingLongName = content.toString(Charsets.UTF_8.name()).trimEnd('\u0000')
                    }
                    '0', '\u0000' -> {
                        result[fullName.trimStart('/')] = TarEntryInfo(mode, content.toByteArray())
                    }
                }
            }
        }
        return result
    }

    private fun readFully(input: java.io.InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val n = input.read(buffer, total, buffer.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun extractAscii(bytes: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val max = offset + length
        while (end < max && bytes[end] != 0.toByte()) {
            end++
        }
        return String(bytes, offset, end - offset, Charsets.UTF_8)
    }
}
