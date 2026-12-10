package org.jetbrains.compose.test.tests.unit

import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.compose.ComposeBuildConfig
import org.jetbrains.compose.desktop.application.dsl.NativeApplicationDistributions
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractNativeDesktopApplicationPackageAppImageTask
import org.jetbrains.compose.internal.Version
import org.jetbrains.compose.resources.COMPOSE_RESOURCES_ARTIFACT
import org.jetbrains.compose.resources.COMPOSE_RESOURCES_GROUP
import org.jetbrains.compose.resources.isComposeResourcesDependency
import org.jetbrains.compose.resources.stageSkikoWindowsRuntimeFiles
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class NativeDesktopSupportTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun testBuildConfigNativeVersions() {
        assertEquals("1.13.0-native1", ComposeBuildConfig.composeVersion)
        assertEquals("0.156.1-native1", ComposeBuildConfig.skikoVersion)
        assertEquals("1.13.0-native1", ComposeBuildConfig.composeGradlePluginVersion)
        assertTrue(Version.fromString("1.13.0-native1") > Version.fromString("1.12.10"))
        assertTrue(Version.fromString("0.156.1-native1") > Version.fromString("0.156.0"))
    }

    @Test
    fun testComposeResourcesDependencyAutoDetection() {
        assertTrue(
            isComposeResourcesDependency(
                COMPOSE_RESOURCES_GROUP,
                COMPOSE_RESOURCES_ARTIFACT,
                "1.13.0-native1"
            )
        )
        assertTrue(
            isComposeResourcesDependency(
                COMPOSE_RESOURCES_GROUP,
                COMPOSE_RESOURCES_ARTIFACT,
                "1.14.0-native2"
            )
        )
        assertTrue(
            isComposeResourcesDependency(
                COMPOSE_RESOURCES_GROUP,
                COMPOSE_RESOURCES_ARTIFACT,
                null
            )
        )
        assertFalse(
            isComposeResourcesDependency(
                COMPOSE_RESOURCES_GROUP,
                COMPOSE_RESOURCES_ARTIFACT,
                "1.0.0"
            )
        )
        assertFalse(
            isComposeResourcesDependency(
                "org.example",
                COMPOSE_RESOURCES_ARTIFACT,
                "1.13.0-native1"
            )
        )
        assertFalse(
            isComposeResourcesDependency(
                COMPOSE_RESOURCES_GROUP,
                "other-component",
                "1.13.0-native1"
            )
        )
    }

    @Test
    fun testStageSkikoWindowsRuntimeFromJarAndNestedEntries() {
        val jarFile = tempDir.resolve("skiko-mingwx64-runtime-windows-x64-0.156.1-native1.jar")
        ZipOutputStream(jarFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
            zos.write("Manifest-Version: 1.0\n".toByteArray())
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("windows-x64/skiko-native-windows-x64.dll"))
            zos.write("fake-dll-bytes".toByteArray())
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("icudtl.dat"))
            zos.write("fake-icu-bytes".toByteArray())
            zos.closeEntry()
        }

        val outDir = tempDir.resolve("bin/mingwX64/debugExecutable")
        val staged = stageSkikoWindowsRuntimeFiles(
            artifacts = listOf(jarFile),
            fallbackDir = null,
            outputDir = outDir
        )

        assertEquals(2, staged.size)
        assertEquals("fake-dll-bytes", outDir.resolve("skiko-native-windows-x64.dll").readText())
        assertEquals("fake-icu-bytes", outDir.resolve("icudtl.dat").readText())
    }

    @Test
    fun testStageSkikoWindowsRuntimeFromFallbackEnvDir() {
        val fallbackDir = tempDir.resolve("fallback-runtime").apply { mkdirs() }
        fallbackDir.resolve("skiko-native-windows-x64.dll").writeText("fallback-dll")
        val nested = fallbackDir.resolve("data").apply { mkdirs() }
        nested.resolve("icudtl.dat").writeText("fallback-icu")

        val outDir = tempDir.resolve("bin/mingwX64/debugTest")
        val staged = stageSkikoWindowsRuntimeFiles(
            artifacts = emptyList(),
            fallbackDir = fallbackDir,
            outputDir = outDir
        )

        assertEquals(2, staged.size)
        assertEquals("fallback-dll", outDir.resolve("skiko-native-windows-x64.dll").readText())
        assertEquals("fallback-icu", outDir.resolve("icudtl.dat").readText())
    }

    @Test
    fun testStageSkikoWindowsRuntimePartialArtifactPlusFallback() {
        val looseDll = tempDir.resolve("skiko-native-windows-x64.dll").apply {
            writeText("artifact-dll")
        }
        val fallbackDir = tempDir.resolve("fallback-only-icu").apply { mkdirs() }
        fallbackDir.resolve("skiko-native-windows-x64.dll").writeText("fallback-dll-should-not-win")
        fallbackDir.resolve("icudtl.dat").writeText("fallback-icu")

        val outDir = tempDir.resolve("out-mixed")
        val staged = stageSkikoWindowsRuntimeFiles(
            artifacts = listOf(looseDll),
            fallbackDir = fallbackDir,
            outputDir = outDir
        )

        assertEquals(2, staged.size)
        assertEquals("artifact-dll", outDir.resolve("skiko-native-windows-x64.dll").readText())
        assertEquals("fallback-icu", outDir.resolve("icudtl.dat").readText())
    }

    @Test
    fun testNativeApplicationDistributionsDsl() {
        val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
        val distributions = project.objects.newInstance(NativeApplicationDistributions::class.java)

        distributions.targetFormats(TargetFormat.AppImage, TargetFormat.Dmg)
        assertEquals(setOf(TargetFormat.AppImage, TargetFormat.Dmg), distributions.targetFormats)

        distributions.windows {
            it.packageVersion = "1.2.3"
            it.console = true
        }
        distributions.linux {
            it.packageName = "my-linux-app"
            it.packageVersion = "1.2.4"
        }

        assertEquals("1.2.3", distributions.windows.packageVersion)
        assertTrue(distributions.windows.console)
        assertEquals("my-linux-app", distributions.linux.packageName)
        assertEquals("1.2.4", distributions.linux.packageVersion)

        assertThrows(IllegalStateException::class.java) {
            distributions.targetFormats(TargetFormat.Msi)
        }
    }

    @Test
    fun testPortableRuntimeFileMatching() {
        assertTrue(AbstractNativeDesktopApplicationPackageAppImageTask.isPortableRuntimeFile("skiko-native-windows-x64.dll", true))
        assertTrue(AbstractNativeDesktopApplicationPackageAppImageTask.isPortableRuntimeFile("icudtl.dat", true))
        assertFalse(AbstractNativeDesktopApplicationPackageAppImageTask.isPortableRuntimeFile("app.exe", true))
        assertFalse(AbstractNativeDesktopApplicationPackageAppImageTask.isPortableRuntimeFile("libfoo.so", true))

        assertTrue(AbstractNativeDesktopApplicationPackageAppImageTask.isPortableRuntimeFile("libskiko.so", false))
        assertTrue(AbstractNativeDesktopApplicationPackageAppImageTask.isPortableRuntimeFile("libdbus-1.so.3", false))
        assertFalse(AbstractNativeDesktopApplicationPackageAppImageTask.isPortableRuntimeFile("app.kexe", false))
        assertFalse(AbstractNativeDesktopApplicationPackageAppImageTask.isPortableRuntimeFile("skiko-native-windows-x64.dll", false))
    }

    @Test
    fun testPortableAppImageAssembly() {
        val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
        val task = project.tasks.register(
            "testAppImage",
            AbstractNativeDesktopApplicationPackageAppImageTask::class.java
        ).get()

        val binDir = tempDir.resolve("bin/mingwX64/releaseExecutable").apply { mkdirs() }
        val exe = binDir.resolve("demo.exe").apply { writeText("MZ-fake-exe") }
        binDir.resolve("skiko-native-windows-x64.dll").writeText("dll-content")
        binDir.resolve("icudtl.dat").writeText("icu-content")
        val resDir = binDir.resolve("compose-resources/composeResources/app/files").apply { mkdirs() }
        resDir.resolve("hello.txt").writeText("hello-world")

        val destDir = tempDir.resolve("dist")
        val appDir = task.assemblePortableAppImage(
            destinationDir = destDir,
            packageName = "MyNativeApp",
            targetFamily = "MINGW",
            executableFile = exe
        )

        assertEquals(destDir.resolve("MyNativeApp"), appDir)
        assertEquals("MZ-fake-exe", appDir.resolve("MyNativeApp.exe").readText())
        assertEquals("dll-content", appDir.resolve("skiko-native-windows-x64.dll").readText())
        assertEquals("icu-content", appDir.resolve("icudtl.dat").readText())
        assertEquals("hello-world", appDir.resolve("compose-resources/composeResources/app/files/hello.txt").readText())
    }
}
