/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.test.tests.unit

import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.compose.desktop.PackageNativeLinuxAppDirTask
import org.jetbrains.compose.desktop.application.internal.appimage.AppImageToolset
import org.jetbrains.compose.desktop.application.internal.appimage.PackageNativeLinuxAppImageTask
import org.jetbrains.compose.desktop.application.internal.nsis.NsisToolset
import org.jetbrains.compose.desktop.generateLinuxAppRunScript
import org.jetbrains.compose.desktop.generateLinuxDesktopEntry
import org.jetbrains.compose.internal.utils.OS
import org.jetbrains.compose.internal.utils.currentOS
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AppImagePackagingTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun testLinuxAppDirCreatesDirIconAndExportsAppDirInAppRun() {
        val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
        val task = project.tasks.register("testAppDirForAppImage", PackageNativeLinuxAppDirTask::class.java).get()

        val binDir = tempDir.resolve("bin").apply { mkdirs() }
        val exe = binDir.resolve("app.kexe").apply { writeText("ELF-EXE") }
        val icon = tempDir.resolve("beaton.png").apply { writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)) }
        val appDir = tempDir.resolve("BeatON.AppDir")

        task.appName.set("BeatON")
        task.appVersion.set("3.1.0")
        task.executable.set(exe)
        task.binaryOutputDirectory.set(binDir)
        task.iconFile.set(icon)
        task.urlSchemes.set(listOf("beaton"))
        task.desktopCategories.set(listOf("AudioVideo", "Audio"))
        task.appDescription.set("BeatON AppImage")
        task.destinationDir.set(appDir)

        task.packageLinux()

        // Both <appName>.png and .DirIcon must exist with identical content
        assertArrayEquals(icon.readBytes(), appDir.resolve("BeatON.png").readBytes())
        assertArrayEquals(icon.readBytes(), appDir.resolve(".DirIcon").readBytes())

        // AppRun exports APPDIR and LD_LIBRARY_PATH
        val appRun = appDir.resolve("AppRun").readText()
        assertTrue(appRun.contains("export APPDIR=\"\$HERE\"\n"), appRun)
        assertTrue(appRun.contains("export LD_LIBRARY_PATH=\"\$HERE/usr/lib:\$HERE/usr/bin\${LD_LIBRARY_PATH:+:\$LD_LIBRARY_PATH}\"\n"))

        val generatedAppRun = generateLinuxAppRunScript("BeatON")
        assertTrue(generatedAppRun.contains("export APPDIR=\"\$HERE\"\n"))

        val desktop = generateLinuxDesktopEntry(
            appName = "BeatON",
            appVersion = "3.1.0",
            iconName = "BeatON",
            categories = listOf("AudioVideo", "Audio"),
            urlSchemes = listOf("beaton"),
            description = "BeatON AppImage"
        )
        assertTrue(desktop.contains("X-AppImage-Version=3.1.0\n"))
        assertTrue(desktop.contains("MimeType=x-scheme-handler/beaton;\n"))
    }

    @Test
    fun testType2AppImageElf64UpdateInfoPatchingAndSquashFsAssembly() {
        val syntheticRuntime = createSyntheticElf64Runtime(updInfoSize = 128)
        assertTrue(AppImageToolset.isElf64Binary(syntheticRuntime))
        assertFalse(AppImageToolset.isElf64Binary(byteArrayOf(0x00, 0x01, 0x02, 0x03)))

        val updSlice = AppImageToolset.findElf64Section(syntheticRuntime, ".upd_info")
        assertNotNull(updSlice)
        assertEquals(128, updSlice!!.size)

        val runtimeFile = tempDir.resolve("runtime-x86_64").apply { writeBytes(syntheticRuntime) }
        val runtimeSha = NsisToolset.sha256Hex(runtimeFile)
        val sqfsPayload = "hsqs-FAKE-SQUASHFS-PAYLOAD-BYTES".toByteArray(Charsets.US_ASCII)
        val sqfsFile = tempDir.resolve("payload.sqfs").apply { writeBytes(sqfsPayload) }
        val outAppImage = tempDir.resolve("out/BeatON-3.1.0-x86_64.AppImage")

        val updateStr = "gh-releases-zsync|monogon|beaton|latest|BeatON-*-x86_64.AppImage.zsync"
        AppImageToolset.assembleType2AppImage(
            runtimeFile = runtimeFile,
            squashFsFile = sqfsFile,
            outputAppImage = outAppImage,
            updateInfo = updateStr,
            expectedRuntimeSha256 = runtimeSha
        )

        assertTrue(outAppImage.isFile)
        assertTrue(outAppImage.canExecute())

        val combined = outAppImage.readBytes()
        assertEquals(syntheticRuntime.size + sqfsPayload.size, combined.size)
        // ELF64 prefix preserved
        assertTrue(AppImageToolset.isElf64Binary(combined))
        // SquashFS bytes concatenated immediately after ELF runtime
        assertArrayEquals(
            sqfsPayload,
            combined.copyOfRange(syntheticRuntime.size, combined.size)
        )
        // .upd_info section contains the exact null-terminated UTF-8 update string
        val embeddedUpd = combined.copyOfRange(updSlice.offset, updSlice.offset + updSlice.size)
        val nullIdx = embeddedUpd.indexOf(0.toByte())
        assertEquals(updateStr, String(embeddedUpd, 0, nullIdx, Charsets.UTF_8))

        // SHA-256 mismatch must fail and remove the corrupted file
        val badRuntime = tempDir.resolve("bad-runtime").apply { writeBytes(syntheticRuntime) }
        assertThrows(IllegalStateException::class.java) {
            AppImageToolset.assembleType2AppImage(
                runtimeFile = badRuntime,
                squashFsFile = sqfsFile,
                outputAppImage = tempDir.resolve("out/ShouldFail.AppImage"),
                expectedRuntimeSha256 = "0".repeat(64)
            )
        }
        assertFalse(badRuntime.exists(), "Corrupted runtime file must be deleted on SHA-256 mismatch")
    }

    @Test
    fun testLiveLinuxMkSquashFsType2AppImageTaskExecution() {
        assumeTrue(currentOS == OS.Linux, "Live mksquashfs AppImage test runs on Linux")
        assumeTrue(AppImageToolset.findMkSquashFs() != null, "Live mksquashfs AppImage test requires mksquashfs")

        val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
        val appDirTask = project.tasks.register("prepAppDir", PackageNativeLinuxAppDirTask::class.java).get()
        val binDir = tempDir.resolve("bin").apply { mkdirs() }
        val exe = binDir.resolve("app.kexe").apply {
            writeText("#!/bin/sh\necho hello-appimage\n")
            setExecutable(true, false)
        }
        val icon = tempDir.resolve("beaton.png").apply { writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)) }
        val appDir = tempDir.resolve("BeatON.AppDir")

        appDirTask.appName.set("BeatON")
        appDirTask.appVersion.set("1.0.0")
        appDirTask.executable.set(exe)
        appDirTask.binaryOutputDirectory.set(binDir)
        appDirTask.iconFile.set(icon)
        appDirTask.urlSchemes.set(listOf("beaton"))
        appDirTask.desktopCategories.set(listOf("AudioVideo"))
        appDirTask.destinationDir.set(appDir)
        appDirTask.packageLinux()

        val syntheticRuntime = tempDir.resolve("runtime-x86_64").apply {
            writeBytes(createSyntheticElf64Runtime(updInfoSize = 256))
        }
        val outAppImage = tempDir.resolve("dist/BeatON-1.0.0-x86_64.AppImage")

        val appImageTask = project.tasks.register("buildAppImage", PackageNativeLinuxAppImageTask::class.java).get()
        appImageTask.appDir.set(appDir)
        appImageTask.appImageEnabled.set(true)
        appImageTask.compression.set("zstd")
        appImageTask.updateInfo.set("gh-releases-zsync|monogon|beaton|latest|BeatON-*-x86_64.AppImage.zsync")
        appImageTask.appImageRuntimePath.set(syntheticRuntime)
        appImageTask.outputAppImage.set(outAppImage)
        appImageTask.packageAppImage()

        assertTrue(outAppImage.isFile && outAppImage.length() > syntheticRuntime.length())
        assertTrue(outAppImage.canExecute())
        val bytes = outAppImage.readBytes()
        assertTrue(AppImageToolset.isElf64Binary(bytes))
        // Verify SquashFS superblock magic "hsqs" starts right after the ELF runtime
        val sqfsOffset = syntheticRuntime.length().toInt()
        assertEquals("hsqs", String(bytes, sqfsOffset, 4, Charsets.US_ASCII))
    }

    /**
     * Constructs a minimal valid little-endian ELF64 binary containing 3 sections:
     * `[0] NULL`, `[1] .shstrtab`, `[2] .upd_info` (zeroed buffer of [updInfoSize] bytes).
     */
    private fun createSyntheticElf64Runtime(updInfoSize: Int): ByteArray {
        val shstrtab = "\u0000.shstrtab\u0000.upd_info\u0000".toByteArray(Charsets.US_ASCII)
        val shstrtabOffset = 64
        val updInfoOffset = shstrtabOffset + shstrtab.size
        val shTableOffset = updInfoOffset + updInfoSize
        val shentSize = 64
        val shNum = 3
        val totalSize = shTableOffset + shentSize * shNum

        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        // ELF64 Header (64 bytes)
        buf.put(0, 0x7F.toByte())
        buf.put(1, 'E'.code.toByte())
        buf.put(2, 'L'.code.toByte())
        buf.put(3, 'F'.code.toByte())
        buf.put(4, 2.toByte()) // ELFCLASS64
        buf.put(5, 1.toByte()) // ELFDATA2LSB
        buf.put(6, 1.toByte()) // EV_CURRENT
        buf.putShort(16, 2) // ET_EXEC
        buf.putShort(18, 62) // EM_X86_64
        buf.putLong(40, shTableOffset.toLong()) // e_shoff
        buf.putShort(52, 64) // e_ehsize
        buf.putShort(58, shentSize.toShort()) // e_shentsize
        buf.putShort(60, shNum.toShort()) // e_shnum
        buf.putShort(62, 1.toShort()) // e_shstrndx = section 1

        // Section 1 data: .shstrtab
        for (i in shstrtab.indices) {
            buf.put(shstrtabOffset + i, shstrtab[i])
        }

        // Section Header 1: .shstrtab (name offset 1)
        val sh1 = shTableOffset + shentSize
        buf.putInt(sh1 + 0, 1) // sh_name
        buf.putInt(sh1 + 4, 3) // SHT_STRTAB
        buf.putLong(sh1 + 24, shstrtabOffset.toLong()) // sh_offset
        buf.putLong(sh1 + 32, shstrtab.size.toLong()) // sh_size

        // Section Header 2: .upd_info (name offset 11 = "\0.shstrtab\0".length)
        val sh2 = shTableOffset + shentSize * 2
        buf.putInt(sh2 + 0, 11) // sh_name
        buf.putInt(sh2 + 4, 1) // SHT_PROGBITS
        buf.putLong(sh2 + 24, updInfoOffset.toLong()) // sh_offset
        buf.putLong(sh2 + 32, updInfoSize.toLong()) // sh_size

        return buf.array()
    }
}
