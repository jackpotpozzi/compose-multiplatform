/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.compose.desktop.nsis

import org.gradle.api.Action
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.jetbrains.compose.desktop.application.dsl.FileAssociation
import java.io.File
import javax.inject.Inject

/**
 * Windows installer scope determining elevation level, default install directory,
 * and registry root (`HKCU`, `HKLM`, or `MultiUser.nsh` `SHCTX`).
 */
enum class WindowsInstallMode {
    PER_USER,
    PER_MACHINE,
    DUAL
}

/**
 * NSIS installer UI presentation style.
 */
enum class NsisUiStyle {
    /** Classic Modern UI 2 wizard (Welcome, optional License/Mode/Components/Directory, InstFiles, Finish). */
    WIZARD,

    /** Minimal single-step progress installer without interactive directory/component pages. */
    ONE_CLICK
}

/**
 * NSIS payload compressor mode.
 */
enum class NsisCompression {
    LZMA_SOLID,
    LZMA,
    ZLIB,
    BZIP2
}

/**
 * Optional branding assets for NSIS Modern UI 2 installers.
 */
abstract class NsisBrandingSettings @Inject constructor(
    objects: ObjectFactory
) {
    /**
     * Header banner image (`.bmp` or `.png`, auto-converted to 24-bit BMP; recommended 150x57).
     */
    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    val headerImage: RegularFileProperty = objects.fileProperty()

    /**
     * Welcome/Finish sidebar image (`.bmp` or `.png`, auto-converted to 24-bit BMP; recommended 164x314).
     */
    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    val sidebarImage: RegularFileProperty = objects.fileProperty()

    /**
     * Optional license text/RTF file displayed on the MUI license page.
     */
    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    val licenseFile: RegularFileProperty = objects.fileProperty()
}

/**
 * Optional Authenticode signing configuration for NSIS setup and uninstaller binaries.
 */
abstract class NsisSigningSettings @Inject constructor(
    objects: ObjectFactory
) {
    /**
     * Enables Authenticode signing via [signCommand]. Defaults to `false`.
     */
    @get:Input
    val enabled: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /**
     * Command line used to sign executables. Occurrence of `{file}` is replaced with the target
     * executable path; if `{file}` is absent, the path is appended as the last argument.
     */
    @get:Input
    @get:Optional
    val signCommand: Property<String> = objects.property(String::class.java)

    /**
     * Uses two-pass NSIS compilation to extract and sign `Uninstall.exe` before embedding it
     * inside the final setup `.exe`. Defaults to `true`.
     */
    @get:Input
    val uninstallerWorkaround: Property<Boolean> = objects.property(Boolean::class.java).convention(true)
}

/**
 * Windows-specific native desktop packaging, PE resource, and NSIS installer settings.
 */
abstract class NativeDesktopWindowsSettings @Inject constructor(
    objects: ObjectFactory
) {
    /**
     * Stable product identity used for the Add/Remove Programs Uninstall registry key and
     * in-place upgrades. When blank, defaults to `appName`.
     */
    @get:Input
    @get:Optional
    val upgradeUuid: Property<String> = objects.property(String::class.java)

    /**
     * Installation scope (`PER_USER`, `PER_MACHINE`, or `DUAL`). Defaults to [WindowsInstallMode.PER_USER].
     */
    @get:Input
    val installMode: Property<WindowsInstallMode> =
        objects.property(WindowsInstallMode::class.java).convention(WindowsInstallMode.PER_USER)

    /**
     * Installer UI style (`WIZARD` or `ONE_CLICK`). Defaults to [NsisUiStyle.WIZARD].
     */
    @get:Input
    val installerUi: Property<NsisUiStyle> =
        objects.property(NsisUiStyle::class.java).convention(NsisUiStyle.WIZARD)

    /**
     * Shows the installation directory chooser page in `WIZARD` mode. Defaults to `true`.
     */
    @get:Input
    val dirChooser: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /**
     * Offers/creates a Desktop shortcut. Defaults to `true`.
     */
    @get:Input
    val desktopShortcut: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /**
     * Optional Start Menu subfolder. When blank, `<appName>.lnk` is placed directly in `$SMPROGRAMS`.
     */
    @get:Input
    @get:Optional
    val startMenuGroup: Property<String> = objects.property(String::class.java).convention("")

    /**
     * Adds an optional "Start on Windows login" section/Run entry. Defaults to `false`.
     */
    @get:Input
    val autostartOption: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /**
     * Offers/performs launching the application after installation finishes. Defaults to `true`.
     */
    @get:Input
    val launchAfterInstall: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /**
     * NSIS payload compression method. Defaults to [NsisCompression.LZMA_SOLID].
     */
    @get:Input
    val compression: Property<NsisCompression> =
        objects.property(NsisCompression::class.java).convention(NsisCompression.LZMA_SOLID)

    /**
     * Minimum Windows build number checked during `.onInit` (default `19041` — Windows 10 2004+).
     * Set to `0` to disable the build check.
     */
    @get:Input
    val minWindowsBuild: Property<Int> = objects.property(Int::class.java).convention(19041)

    /**
     * MUI2 languages embedded in the installer. Normalized so `"English"` is always first.
     */
    @get:Input
    val languages: ListProperty<String> =
        objects.listProperty(String::class.java).convention(listOf("English"))

    /**
     * Optional NSIS paths (e.g. `\$LOCALAPPDATA\\MyApp`) offered for deletion on interactive
     * uninstall (`/SD IDNO`). Never deleted during silent (`/S`) or `/Update` uninstalls.
     */
    @get:Input
    val appDataPaths: ListProperty<String> =
        objects.listProperty(String::class.java).convention(emptyList())

    /**
     * CLI argument sent to an existing running application instance to request a graceful exit
     * before replacing or removing files. Defaults to `"--exit"`.
     */
    @get:Input
    @get:Optional
    val preInstallExitArg: Property<String> = objects.property(String::class.java).convention("--exit")

    /**
     * CLI argument invoked on the installed executable during non-update uninstall before files
     * are removed. Defaults to `"--uninstall"`.
     */
    @get:Input
    @get:Optional
    val preUninstallArg: Property<String> = objects.property(String::class.java).convention("--uninstall")

    /**
     * Additional CLI argument appended alongside [preUninstallArg] when the user opts to remove
     * user data during an interactive uninstall. Defaults to `"--remove-data"`.
     */
    @get:Input
    @get:Optional
    val preUninstallRemoveDataArg: Property<String> =
        objects.property(String::class.java).convention("--remove-data")

    /**
     * Compiles and embeds Windows PE resources (application manifest, version info, and `.ico`)
     * into Kotlin/Native `mingwX64` executables via `windres`. Defaults to `true`.
     */
    @get:Input
    val embedPeResources: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /**
     * Explicit NSIS installation directory containing `makensis.exe` / `makensis`.
     */
    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    val nsisToolDir: DirectoryProperty = objects.directoryProperty()

    /**
     * Windows file associations registered by the installer and cleaned up on uninstall.
     */
    @get:Input
    val fileAssociations: ListProperty<FileAssociation> =
        objects.listProperty(FileAssociation::class.java).convention(emptyList())

    /**
     * Branding images and license page configuration.
     */
    @get:Nested
    val branding: NsisBrandingSettings = objects.newInstance(NsisBrandingSettings::class.java)

    /**
     * Authenticode signing settings.
     */
    @get:Nested
    val signing: NsisSigningSettings = objects.newInstance(NsisSigningSettings::class.java)

    /**
     * Raw NSIS snippet injected into the install section before copying application files.
     */
    @get:Input
    @get:Optional
    val customPreInstallNsi: Property<String> = objects.property(String::class.java)

    /**
     * Raw NSIS snippet injected into the install section after registering ARP and shortcuts.
     */
    @get:Input
    @get:Optional
    val customPostInstallNsi: Property<String> = objects.property(String::class.java)

    /**
     * Raw NSIS snippet injected into `Section "Uninstall"` before deleting installed files.
     */
    @get:Input
    @get:Optional
    val customPreUninstallNsi: Property<String> = objects.property(String::class.java)

    @JvmOverloads
    fun fileAssociation(
        mimeType: String,
        extension: String,
        description: String,
        iconFile: File? = null
    ) {
        fileAssociations.add(FileAssociation(mimeType, extension, description, iconFile))
    }

    fun branding(action: Action<in NsisBrandingSettings>) {
        action.execute(branding)
    }

    fun signing(action: Action<in NsisSigningSettings>) {
        action.execute(signing)
    }
}

/**
 * Linux-specific native desktop packaging and Type-2 AppImage settings.
 */
abstract class NativeDesktopLinuxSettings @Inject constructor(
    objects: ObjectFactory
) {
    /**
     * Enables Type-2 AppImage packaging tasks. Defaults to `true`.
     */
    @get:Input
    val appImageEnabled: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /**
     * SquashFS compression algorithm passed to `mksquashfs` / `appimagetool` (e.g. `"zstd"`, `"gzip"`).
     * Defaults to `"zstd"`.
     */
    @get:Input
    val appImageCompression: Property<String> = objects.property(String::class.java).convention("zstd")

    /**
     * Optional AppImage update information string (e.g. `"gh-releases-zsync|owner|repo|latest|*.AppImage.zsync"`).
     */
    @get:Input
    @get:Optional
    val appImageUpdateInfo: Property<String> = objects.property(String::class.java)

    /**
     * Optional explicit path to `appimagetool` executable.
     */
    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    val appImageToolPath: RegularFileProperty = objects.fileProperty()

    /**
     * Optional explicit path to a static Type-2 AppImage `runtime-x86_64` binary.
     */
    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    val appImageRuntimePath: RegularFileProperty = objects.fileProperty()
}
