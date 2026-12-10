/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.desktop.application.tasks

import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.compose.desktop.tasks.AbstractComposeDesktopTask
import org.jetbrains.compose.internal.utils.clearDirs
import org.jetbrains.compose.internal.utils.ioFile
import org.jetbrains.compose.internal.utils.ioFileOrNull
import org.jetbrains.compose.internal.utils.property
import org.jetbrains.compose.resources.NATIVE_DESKTOP_COMPOSE_RESOURCES_ROOT_DIR
import java.io.File

@DisableCachingByDefault(because = "Assembles portable native desktop application directory")
abstract class AbstractNativeDesktopApplicationPackageAppImageTask : AbstractComposeDesktopTask() {
    @get:Input
    val packageName: Property<String> = objects.property()

    @get:Input
    val packageVersion: Property<String> = objects.property<String>().value("1.0.0")

    @get:Input
    val targetFamily: Property<String> = objects.property()

    @get:InputFile
    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    val executable: RegularFileProperty = objects.fileProperty()

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    val iconFile: RegularFileProperty = objects.fileProperty()

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    val licenseFile: RegularFileProperty = objects.fileProperty()

    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val appResourcesRootDir: DirectoryProperty = objects.directoryProperty()

    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val composeResourcesDirs: ConfigurableFileCollection = objects.fileCollection()

    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    val nativeRuntimeFiles: ConfigurableFileCollection = objects.fileCollection()

    @get:OutputDirectory
    val destinationDir: DirectoryProperty = objects.directoryProperty()

    @TaskAction
    fun run() {
        fileOperations.clearDirs(destinationDir)
        assemblePortableAppImage(
            destinationDir = destinationDir.ioFile,
            packageName = packageName.get(),
            targetFamily = targetFamily.get(),
            executableFile = executable.ioFile,
            iconFile = iconFile.ioFileOrNull,
            licenseFile = licenseFile.ioFileOrNull,
            appResourcesRootDir = appResourcesRootDir.ioFileOrNull,
            composeResourcesDirs = composeResourcesDirs,
            extraNativeRuntimeFiles = nativeRuntimeFiles.files
        )
    }

    internal fun assemblePortableAppImage(
        destinationDir: File,
        packageName: String,
        targetFamily: String,
        executableFile: File,
        iconFile: File? = null,
        licenseFile: File? = null,
        appResourcesRootDir: File? = null,
        composeResourcesDirs: FileCollection? = null,
        extraNativeRuntimeFiles: Collection<File> = emptyList()
    ): File {
        val isWindows = targetFamily.equals("MINGW", ignoreCase = true)
        val appDir = destinationDir.resolve(packageName).apply { mkdirs() }

        val targetExecutableName = if (isWindows && !packageName.endsWith(".exe", ignoreCase = true)) {
            "$packageName.exe"
        } else {
            packageName
        }
        val appExecutableFile = appDir.resolve(targetExecutableName)
        executableFile.copyTo(appExecutableFile, overwrite = true)
        if (!isWindows) {
            appExecutableFile.setExecutable(true)
        }

        val binaryDir = executableFile.parentFile
        val targetResourcesDir = appDir.resolve(NATIVE_DESKTOP_COMPOSE_RESOURCES_ROOT_DIR)
        val stagedResourcesDir = binaryDir?.resolve(NATIVE_DESKTOP_COMPOSE_RESOURCES_ROOT_DIR)
        val hasStagedResources = stagedResourcesDir != null && stagedResourcesDir.isDirectory
        val hasExtraComposeResources = composeResourcesDirs != null && !composeResourcesDirs.isEmpty

        if (hasStagedResources || hasExtraComposeResources) {
            targetResourcesDir.mkdirs()
            fileOperations.copy { copySpec ->
                copySpec.duplicatesStrategy = DuplicatesStrategy.INCLUDE
                if (hasStagedResources) {
                    copySpec.from(stagedResourcesDir)
                } else if (hasExtraComposeResources) {
                    copySpec.from(composeResourcesDirs)
                }
                copySpec.into(targetResourcesDir)
            }
        }

        // Copy staged native runtime libraries (DLLs, icudtl.dat, shared objects) sitting next to the executable
        binaryDir?.listFiles()
            ?.filter { it.isFile && isPortableRuntimeFile(it.name, isWindows) }
            ?.forEach { runtimeFile ->
                runtimeFile.copyTo(appDir.resolve(runtimeFile.name), overwrite = true)
            }

        extraNativeRuntimeFiles
            .filter { it.isFile }
            .forEach { runtimeFile ->
                runtimeFile.copyTo(appDir.resolve(runtimeFile.name), overwrite = true)
            }

        if (iconFile != null && iconFile.isFile) {
            val iconExt = iconFile.extension.takeIf { it.isNotEmpty() }
            val targetIconName = if (iconExt != null) "$packageName.$iconExt" else iconFile.name
            iconFile.copyTo(appDir.resolve(targetIconName), overwrite = true)
        }

        if (licenseFile != null && licenseFile.isFile) {
            licenseFile.copyTo(appDir.resolve(licenseFile.name), overwrite = true)
        }

        if (appResourcesRootDir != null && appResourcesRootDir.isDirectory) {
            fileOperations.copy { copySpec ->
                copySpec.duplicatesStrategy = DuplicatesStrategy.INCLUDE
                copySpec.from(appResourcesRootDir)
                copySpec.into(appDir)
            }
        }

        return appDir
    }

    companion object {
        internal fun isPortableRuntimeFile(fileName: String, isWindows: Boolean): Boolean =
            if (isWindows) {
                fileName.endsWith(".dll", ignoreCase = true) || fileName.equals("icudtl.dat", ignoreCase = true)
            } else {
                fileName.endsWith(".so") || fileName.contains(".so.")
            }
    }
}
