/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.test.tests.unit

import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.compose.desktop.application.internal.nsis.CompileNativeWindowsResourcesTask
import org.jetbrains.compose.desktop.application.internal.nsis.NsisScriptGenerator
import org.jetbrains.compose.desktop.application.internal.nsis.WindowsPeResourceConfig
import org.jetbrains.compose.desktop.application.internal.nsis.WindowsPeResources
import org.jetbrains.compose.internal.utils.OS
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WindowsPeResourcesTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun testApplicationManifestMatchesOpenSenseSpec() {
        val manifest = WindowsPeResources.generateApplicationManifest()
        assertTrue(manifest.contains("""<requestedExecutionLevel level="asInvoker" uiAccess="false" />"""))
        assertTrue(manifest.contains("""<supportedOS Id="{8e0f7a12-bfb3-4fe8-b9a5-48fd50a15a9a}" />"""))
        assertTrue(manifest.contains("""<dpiAwareness xmlns="http://schemas.microsoft.com/SMI/2016/WindowsSettings">PerMonitorV2</dpiAwareness>"""))
        assertTrue(manifest.contains("""name="Microsoft.Windows.Common-Controls" version="6.0.0.0""""))
    }

    @Test
    fun testVersionParsingAndRcGeneration() {
        assertEquals("1.2.3.0", NsisScriptGenerator.normalizePeVersion("1.2.3"))
        assertEquals("2.0.0.0", NsisScriptGenerator.normalizePeVersion("2.0-beta1"))
        assertEquals("2026.12.11.4", NsisScriptGenerator.normalizePeVersion("2026.12.11.4"))
        assertEquals("1.0.0.0", NsisScriptGenerator.normalizePeVersion("unspecified"))

        val rcWithIcon = WindowsPeResources.generateResourceScript(
            WindowsPeResourceConfig(
                appName = "BeatON",
                appVersion = "2.4.1-rc2",
                originalFilename = "BeatON.exe",
                vendor = "Monogon \"Audio\"",
                description = "BeatON Desktop Studio",
                copyright = "Copyright 2026 Monogon",
                iconPath = "assets\\beaton.ico",
                manifestPath = "app.manifest"
            )
        )
        assertTrue(rcWithIcon.contains("""1 ICON "assets/beaton.ico""""))
        assertTrue(rcWithIcon.contains("""1 24 "app.manifest""""))
        assertTrue(rcWithIcon.contains("VS_VERSION_INFO VERSIONINFO"))
        assertTrue(rcWithIcon.contains("FILEVERSION 2, 4, 1, 0"))
        assertTrue(rcWithIcon.contains("PRODUCTVERSION 2, 4, 1, 0"))
        assertTrue(rcWithIcon.contains("""VALUE "CompanyName", "Monogon \"Audio\"""""))
        assertTrue(rcWithIcon.contains("""VALUE "FileDescription", "BeatON Desktop Studio""""))
        assertTrue(rcWithIcon.contains("""VALUE "FileVersion", "2.4.1-rc2""""))
        assertTrue(rcWithIcon.contains("""VALUE "InternalName", "BeatON""""))
        assertTrue(rcWithIcon.contains("""VALUE "LegalCopyright", "Copyright 2026 Monogon""""))
        assertTrue(rcWithIcon.contains("""VALUE "OriginalFilename", "BeatON.exe""""))
        assertTrue(rcWithIcon.contains("""VALUE "ProductName", "BeatON""""))
        assertTrue(rcWithIcon.contains("""VALUE "ProductVersion", "2.4.1-rc2""""))

        val rcNoIcon = WindowsPeResources.generateResourceScript(
            WindowsPeResourceConfig(
                appName = "MinimalApp",
                appVersion = "1.0.0",
                originalFilename = "MinimalApp.exe"
            )
        )
        assertFalse(rcNoIcon.contains("1 ICON"))
        assertTrue(rcNoIcon.contains("""1 24 "app.manifest""""))
    }

    @Test
    fun testFindWindresResolutionOrder() {
        val konanDir = tempDir.resolve("konan")
        val mingwWindres = konanDir
            .resolve("dependencies/msys2-mingw-w64-x86_64-2/bin/windres.exe")
            .apply { parentFile.mkdirs(); writeText("mingw-windres") }
        val pathDir = tempDir.resolve("path-bin").apply { mkdirs() }
        val pathLlvmWindres = pathDir.resolve("llvm-windres.exe").apply { writeText("llvm-windres") }

        val fromKonan = WindowsPeResources.findWindres(
            konanDataDir = konanDir.absolutePath,
            userHome = tempDir.resolve("empty-home").absolutePath,
            systemPath = pathDir.absolutePath,
            os = OS.Windows
        )
        assertEquals(mingwWindres.canonicalFile, fromKonan?.canonicalFile)

        val fromPath = WindowsPeResources.findWindres(
            konanDataDir = tempDir.resolve("missing-konan").absolutePath,
            userHome = tempDir.resolve("empty-home").absolutePath,
            systemPath = pathDir.absolutePath,
            os = OS.Windows
        )
        assertEquals(pathLlvmWindres.canonicalFile, fromPath?.canonicalFile)
    }

    @Test
    fun testLiveCompileNativeWindowsResourcesProducesPeX64Coff() {
        val windres = WindowsPeResources.findWindres()
        assumeTrue(windres != null, "Live windres compilation requires windres in KONAN_DATA_DIR or PATH")

        val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
        val task = project.tasks.register("testCompileRes", CompileNativeWindowsResourcesTask::class.java).get()

        val icoFile = writeMinimalValidIco(tempDir.resolve("test.ico"))
        val srcDir = tempDir.resolve("res-src")
        val outRes = tempDir.resolve("res-out/app-resources.res")

        task.appName.set("BeatON")
        task.appVersion.set("1.3.7")
        task.vendor.set("Monogon")
        task.appDescription.set("BeatON Native Player")
        task.copyright.set("© Monogon")
        task.originalFilename.set("BeatON.exe")
        task.iconFile.set(icoFile)
        task.konanDataDirEnv.set(System.getenv("KONAN_DATA_DIR"))
        task.outputDir.set(srcDir)
        task.compiledResourceFile.set(outRes)

        task.compileResources()

        assertTrue(srcDir.resolve("app.manifest").isFile)
        assertTrue(srcDir.resolve("app.rc").isFile)
        assertTrue(outRes.isFile && outRes.length() > 200, "Compiled COFF .res must be non-empty")

        // Verify COFF header machine == 0x8664 (IMAGE_FILE_MACHINE_AMD64)
        val bytes = outRes.readBytes()
        val machine = ByteBuffer.wrap(bytes, 0, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
        assertEquals(0x8664, machine, "Compiled COFF resource must target pe-x86-64 (AMD64)")
        assertNotNull(bytes.indexOfAscii(".rsrc"))
        // Verify UTF-8 codepage (-c 65001) encoded "© Monogon" cleanly into UTF-16LE without mojibake
        val utf16Copyright = "© Monogon".toByteArray(Charsets.UTF_16LE)
        assertTrue(bytes.containsBytes(utf16Copyright), "Compiled PE resource must preserve UTF-16LE '© Monogon'")
    }

    private fun ByteArray.containsBytes(target: ByteArray): Boolean {
        outer@ for (i in 0..(size - target.size)) {
            for (j in target.indices) {
                if (this[i + j] != target[j]) continue@outer
            }
            return true
        }
        return false
    }

    private fun ByteArray.indexOfAscii(needle: String): Int? {
        val target = needle.toByteArray(Charsets.US_ASCII)
        outer@ for (i in 0..(size - target.size)) {
            for (j in target.indices) {
                if (this[i + j] != target[j]) continue@outer
            }
            return i
        }
        return null
    }

    companion object {
        /**
         * Writes a valid 1x1 32-bit BGRA Windows `.ico` file (70 bytes).
         */
        fun writeMinimalValidIco(file: File): File {
            file.parentFile?.mkdirs()
            val buf = ByteBuffer.allocate(6 + 16 + 40 + 4 + 4).order(ByteOrder.LITTLE_ENDIAN)
            // ICONDIR
            buf.putShort(0) // reserved
            buf.putShort(1) // type = ICO
            buf.putShort(1) // image count
            // ICONDIRENTRY
            buf.put(1) // width = 1
            buf.put(1) // height = 1
            buf.put(0) // color count
            buf.put(0) // reserved
            buf.putShort(1) // planes
            buf.putShort(32) // bpp
            buf.putInt(40 + 4 + 4) // size of DIB data
            buf.putInt(6 + 16) // offset to DIB data
            // BITMAPINFOHEADER (40 bytes)
            buf.putInt(40) // header size
            buf.putInt(1) // width
            buf.putInt(2) // height * 2 (XOR + AND masks)
            buf.putShort(1) // planes
            buf.putShort(32) // bpp
            buf.putInt(0) // BI_RGB
            buf.putInt(8) // image size
            buf.putInt(0) // xppm
            buf.putInt(0) // yppm
            buf.putInt(0) // clr used
            buf.putInt(0) // clr important
            // 1x1 BGRA pixel (opaque blue)
            buf.put(0xFF.toByte()); buf.put(0x60); buf.put(0x20); buf.put(0xFF.toByte())
            // 1x1 AND mask (4-byte aligned)
            buf.putInt(0)
            file.writeBytes(buf.array())
            return file
        }
    }
}
