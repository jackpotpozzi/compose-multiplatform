/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.desktop.application.internal

import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.tasks.TaskContainer
import org.gradle.api.tasks.TaskProvider
import org.jetbrains.compose.desktop.application.dsl.NativeApplication
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractNativeDesktopApplicationPackageAppImageTask
import org.jetbrains.compose.desktop.application.tasks.AbstractNativeMacApplicationPackageAppDirTask
import org.jetbrains.compose.desktop.application.tasks.AbstractNativeMacApplicationPackageDmgTask
import org.jetbrains.compose.desktop.application.tasks.AbstractNativeMacApplicationPackageTask
import org.jetbrains.compose.desktop.tasks.AbstractUnpackDefaultComposeApplicationResourcesTask
import org.jetbrains.compose.internal.utils.OS
import org.jetbrains.compose.internal.utils.currentOS
import org.jetbrains.compose.internal.utils.joinLowerCamelCase
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBinary
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeOutputKind
import org.jetbrains.kotlin.konan.target.Family
import java.util.*

internal fun configureNativeApplication(
    project: Project,
    app: NativeApplication,
    unpackDefaultResources: TaskProvider<AbstractUnpackDefaultComposeApplicationResourcesTask>
) {
    for (target in app._targets) {
        when (target.konanTarget.family) {
            Family.OSX -> {
                if (currentOS == OS.MacOS) {
                    configureNativeApplication(project, app, target, unpackDefaultResources)
                }
            }
            Family.MINGW, Family.LINUX -> {
                configureNativeDesktopApplication(project, app, target, unpackDefaultResources)
            }
            else -> Unit
        }
    }
}

private fun configureNativeDesktopApplication(
    project: Project,
    app: NativeApplication,
    target: KotlinNativeTarget,
    unpackDefaultResources: TaskProvider<AbstractUnpackDefaultComposeApplicationResourcesTask>
) {
    for (binary in target.binaries) {
        if (binary.outputKind == NativeOutputKind.EXECUTABLE) {
            configureNativeDesktopBinary(project, app, binary, unpackDefaultResources)
        }
    }
}

private fun configureNativeDesktopBinary(
    project: Project,
    app: NativeApplication,
    binary: NativeBinary,
    unpackDefaultResources: TaskProvider<AbstractUnpackDefaultComposeApplicationResourcesTask>
) {
    val family = binary.target.konanTarget.family
    val createDistributable = project.tasks.composeDesktopNativeTask<AbstractNativeDesktopApplicationPackageAppImageTask>(
        desktopNativeTaskName("createDistributableNative", binary)
    ) {
        packageName.set(project.provider {
            when (family) {
                Family.LINUX -> app.distributions.linux.packageName
                else -> null
            } ?: app.distributions.packageName ?: project.name
        })
        packageVersion.set(project.provider {
            when (family) {
                Family.MINGW -> app.distributions.windows.packageVersion
                Family.LINUX -> app.distributions.linux.packageVersion
                else -> null
            } ?: app.distributions.packageVersion
                ?: project.version.toString().takeIf { it != "unspecified" }
                ?: "1.0.0"
        })
        targetFamily.set(family.name)
        destinationDir.set(
            app.distributions.outputBaseDir.dir(
                "${app.name}/native-${binary.target.name}-${binary.buildType.name.lowercase()}-${TargetFormat.AppImage.id}"
            )
        )

        dependsOn(unpackDefaultResources)
        val platformIcon = when (family) {
            Family.MINGW -> app.distributions.windows.iconFile
            Family.LINUX -> app.distributions.linux.iconFile
            else -> null
        }
        val defaultIcon = when (family) {
            Family.MINGW -> unpackDefaultResources.flatMap { it.resources.windowsIcon }
            Family.LINUX -> unpackDefaultResources.flatMap { it.resources.linuxIcon }
            else -> null
        }
        if (platformIcon != null && defaultIcon != null) {
            iconFile.set(platformIcon.orElse(defaultIcon))
        }
        licenseFile.set(app.distributions.licenseFile)
        appResourcesRootDir.set(app.distributions.appResourcesRootDir)

        dependsOn(binary.linkTaskProvider)
        executable.set(project.layout.file(binary.linkTaskProvider.map { it.binary.outputFile }))

        val binaryResources = (binary.compilation.associatedCompilations + binary.compilation).flatMap { compilation ->
            compilation.allKotlinSourceSets.map { it.resources }
        }
        composeResourcesDirs.setFrom(binaryResources)
    }

    if (TargetFormat.AppImage in app.distributions.targetFormats) {
        project.tasks.composeDesktopNativeTask<DefaultTask>(
            desktopNativeTaskName("packageAppImageNative", binary)
        ) {
            dependsOn(createDistributable)
        }
    }
}

private fun configureNativeApplication(
    project: Project,
    app: NativeApplication,
    target: KotlinNativeTarget,
    unpackDefaultResources: TaskProvider<AbstractUnpackDefaultComposeApplicationResourcesTask>
) {
    for (binary in target.binaries) {
        if (binary.outputKind == NativeOutputKind.EXECUTABLE) {
            configureNativeApplication(project, app, binary, unpackDefaultResources)
        }
    }
}

private fun configureNativeApplication(
    project: Project,
    app: NativeApplication,
    binary: NativeBinary,
    unpackDefaultResources: TaskProvider<AbstractUnpackDefaultComposeApplicationResourcesTask>
) {
    val createDistributable = project.tasks.composeDesktopNativeTask<AbstractNativeMacApplicationPackageAppDirTask>(
        desktopNativeTaskName("createDistributableNative", binary)
    ) {
        configureNativePackageTask(app, binary, TargetFormat.AppImage)

        dependsOn(unpackDefaultResources)
        val macIcon = app.distributions.macOS.iconFile
        val defaultIcon = unpackDefaultResources.flatMap { it.resources.macIcon }
        iconFile.set(macIcon.orElse(defaultIcon))

        dependsOn(binary.linkTaskProvider)
        executable.set(project.layout.file(binary.linkTaskProvider.map { it.binary.outputFile }))
        appCategory.set(project.provider { app.distributions.macOS.appCategory ?: "Unknown" })
        copyright.set(project.provider {
            app.distributions.copyright ?: "Copyright (C) ${Calendar.getInstance().get(Calendar.YEAR)}"
        })
        if (binary.outputKind == NativeOutputKind.EXECUTABLE) {
            val binaryResources = (binary.compilation.associatedCompilations + binary.compilation).flatMap { compilation ->
                compilation.allKotlinSourceSets.map { it.resources }
            }
            composeResourcesDirs.setFrom(binaryResources)
        }
    }

    if (TargetFormat.Dmg in app.distributions.targetFormats) {
        val packageDmg = project.tasks.composeDesktopNativeTask<AbstractNativeMacApplicationPackageDmgTask>(
            desktopNativeTaskName("packageDmgNative", binary)
        ) {
            configureNativePackageTask(app, binary, TargetFormat.Dmg)

            dependsOn(createDistributable)
            appDir.set(createDistributable.flatMap { it.destinationDir })

            installDir.set(project.provider {
                app.distributions.macOS.installationPath ?: "/Applications"
            })
        }
    }
}

private fun AbstractNativeMacApplicationPackageTask.configureNativePackageTask(
    app: NativeApplication,
    binary: NativeBinary,
    format: TargetFormat
) {
    packageName.set(project.provider {
        app.distributions.macOS.packageName
            ?: app.distributions.packageName
            ?: project.name
    })

    // todo: dmg package version
    packageVersion.set(
        project.provider {
            app.distributions.macOS.packageVersion
                ?: app.distributions.packageVersion
                ?: project.version.toString().takeIf { it != "unspecified" }
                ?: "1.0.0"
        }
    )

    destinationDir.set(app.distributions.outputBaseDir.dir(
        "${app.name}/native-${binary.target.name}-${binary.buildType.name.lowercase()}-${format.id}"
    ))
}

private fun desktopNativeTaskName(action: String, binary: NativeBinary): String =
    joinLowerCamelCase(action, binary.buildType.name.lowercase(), binary.target.name)

private inline fun <reified T : Task> TaskContainer.composeDesktopNativeTask(
    name: String,
    args: List<Any> = emptyList(),
    noinline configureFn: T.() -> Unit = {}
) = register(name, T::class.java, *args.toTypedArray()).apply {
    configure {
        it.group = "compose desktop (native)"
        it.configureFn()
    }
}