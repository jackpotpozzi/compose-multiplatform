package org.jetbrains.compose.resources

import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.Usage
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.FileCollection
import org.gradle.api.logging.Logger
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.compose.internal.utils.dependsOn
import org.jetbrains.compose.internal.utils.joinLowerCamelCase
import org.jetbrains.compose.internal.utils.registerOrConfigure
import org.jetbrains.compose.internal.utils.uppercaseFirstChar
import org.jetbrains.kotlin.gradle.ComposeKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.extraProperties
import org.jetbrains.kotlin.gradle.plugin.mpp.Executable
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBinary
import org.jetbrains.kotlin.gradle.plugin.mpp.TestExecutable
import org.jetbrains.kotlin.gradle.plugin.mpp.resources.KotlinTargetResourcesPublication
import org.jetbrains.kotlin.konan.target.Family
import java.io.File
import java.util.zip.ZipFile

internal const val NATIVE_DESKTOP_COMPOSE_RESOURCES_ROOT_DIR = "compose-resources"
internal val NATIVE_DESKTOP_FAMILIES = setOf(Family.MINGW, Family.LINUX)

internal const val SKIKO_GROUP = "org.jetbrains.skiko"
internal const val SKIKO_MINGW_RUNTIME_ARTIFACT = "skiko-mingwx64-runtime-windows-x64"
internal const val SKIKO_NATIVE_WIN_RUNTIME_DIR_ENV = "SKIKO_NATIVE_WIN_RUNTIME_DIR"
internal val SKIKO_WINDOWS_RUNTIME_FILES = setOf("skiko-native-windows-x64.dll", "icudtl.dat")

internal fun copyComposeResourcesNativeTaskName(targetName: String, binaryName: String): String =
    "copyComposeResourcesFor${targetName.uppercaseFirstChar()}${binaryName.uppercaseFirstChar()}"

internal fun stageSkikoNativeRuntimeTaskName(targetName: String, binaryName: String): String =
    "stageSkikoNativeRuntimeFor${targetName.uppercaseFirstChar()}${binaryName.uppercaseFirstChar()}"

@OptIn(ComposeKotlinGradlePluginApi::class)
internal fun Project.configureNativeDesktopResources(
    kotlinExtension: KotlinMultiplatformExtension,
    kmpResourcesAreAvailable: Boolean
) {
    kotlinExtension.targets.withType(KotlinNativeTarget::class.java).all { nativeTarget ->
        val family = nativeTarget.konanTarget.family
        if (family !in NATIVE_DESKTOP_FAMILIES) return@all

        nativeTarget.binaries.withType(NativeBinary::class.java)
            .matching { binary -> binary is Executable || binary is TestExecutable }
            .all { binary ->
                val copyResourcesTask = tasks.registerOrConfigure<Copy>(
                    copyComposeResourcesNativeTaskName(nativeTarget.targetName, binary.name)
                ) {
                    duplicatesStrategy = DuplicatesStrategy.INCLUDE
                    from({
                        (binary.compilation.associatedCompilations + binary.compilation).flatMap { compilation ->
                            compilation.allKotlinSourceSets.map { ss -> ss.resources }
                        }
                    })
                    if (kmpResourcesAreAvailable && extraProperties.has(KMP_RES_EXT)) {
                        val kmpResources = extraProperties.get(KMP_RES_EXT) as KotlinTargetResourcesPublication
                        from(kmpResources.resolveResources(nativeTarget))
                    }
                    into(binary.outputDirectory.resolve(NATIVE_DESKTOP_COMPOSE_RESOURCES_ROOT_DIR))
                }
                binary.linkTaskProvider.dependsOn(copyResourcesTask)

                if (family == Family.MINGW) {
                    configureWindowsSkikoRuntimeStaging(nativeTarget, binary)
                }
            }
    }
}

private fun Project.configureWindowsSkikoRuntimeStaging(
    nativeTarget: KotlinNativeTarget,
    binary: NativeBinary
) {
    val compilationConfigs = (binary.compilation.associatedCompilations + binary.compilation)
        .flatMap { compilation ->
            listOfNotNull(
                compilation.compileDependencyConfigurationName,
                compilation.runtimeDependencyConfigurationName
            ).mapNotNull { configName -> configurations.findByName(configName) }
        }
        .distinct()

    val skikoRuntimeConfigName = joinLowerCamelCase(
        "skikoNativeRuntime",
        nativeTarget.targetName,
        binary.compilation.name
    )
    val skikoRuntimeConfig = configurations.findByName(skikoRuntimeConfigName)
        ?: configurations.create(skikoRuntimeConfigName) { config ->
            config.isCanBeConsumed = false
            config.isCanBeResolved = true
            config.isTransitive = false
            config.defaultDependencies { deps ->
                val skikoVersion = detectResolvedSkikoVersion(compilationConfigs)
                if (skikoVersion != null) {
                    deps.add(
                        dependencies.create("$SKIKO_GROUP:$SKIKO_MINGW_RUNTIME_ARTIFACT:$skikoVersion")
                    )
                }
            }
        }

    val directRuntimeFiles: List<FileCollection> = compilationConfigs.flatMap { config ->
        listOf(
            config.incoming.artifactView { view ->
                view.isLenient = true
                view.componentFilter { component ->
                    component is ModuleComponentIdentifier &&
                        component.group == SKIKO_GROUP &&
                        (component.module == SKIKO_MINGW_RUNTIME_ARTIFACT || component.module.contains("runtime-windows"))
                }
            }.files,
            skikoNativeRuntimeVariantFiles(config, "skiko-runtime"),
            skikoNativeRuntimeVariantFiles(config, "skiko-native-runtime")
        )
    }

    val resolvedRuntimeConfigFiles = skikoRuntimeConfig.incoming.artifactView { view ->
        view.isLenient = true
    }.files

    val stageTask = tasks.registerOrConfigure<StageSkikoNativeRuntimeTask>(
        stageSkikoNativeRuntimeTaskName(nativeTarget.targetName, binary.name)
    ) {
        runtimeArtifacts.from(resolvedRuntimeConfigFiles)
        directRuntimeFiles.forEach { runtimeArtifacts.from(it) }
        fallbackRuntimeDir.set(providers.environmentVariable(SKIKO_NATIVE_WIN_RUNTIME_DIR_ENV))
        outputDirectory.set(binary.outputDirectory)
        outputs.files(
            SKIKO_WINDOWS_RUNTIME_FILES.map { fileName -> binary.outputDirectory.resolve(fileName) }
        )
        mustRunAfter(tasks.matching { it.name == "clean" })
    }

    binary.linkTaskProvider.dependsOn(stageTask)
}

private fun Project.skikoNativeRuntimeVariantFiles(
    config: Configuration,
    usageName: String
): FileCollection = config.incoming.artifactView { view ->
    view.isLenient = true
    @Suppress("UnstableApiUsage")
    view.withVariantReselection()
    view.componentFilter { component ->
        component is ModuleComponentIdentifier && component.group == SKIKO_GROUP
    }
    view.attributes { attributes ->
        config.attributes.keySet().forEach { key ->
            @Suppress("UNCHECKED_CAST")
            attributes.attribute(
                key as Attribute<Any>,
                config.attributes.getAttribute(key) as Any
            )
        }
        attributes.attribute(
            Usage.USAGE_ATTRIBUTE,
            objects.named(Usage::class.java, usageName)
        )
    }
}.files

private fun detectResolvedSkikoVersion(configurations: List<Configuration>): String? {
    var fallbackVersion: String? = null
    for (config in configurations) {
        if (!config.isCanBeResolved) continue
        val lenient = runCatching { config.resolvedConfiguration.lenientConfiguration }.getOrNull() ?: continue
        for (dep in lenient.allModuleDependencies) {
            if (dep.moduleGroup == SKIKO_GROUP) {
                if (dep.moduleName == SKIKO_MINGW_RUNTIME_ARTIFACT || dep.moduleName == "skiko-mingwx64") {
                    return dep.moduleVersion
                }
                if (fallbackVersion == null) {
                    fallbackVersion = dep.moduleVersion
                }
            }
        }
        for (unresolved in lenient.unresolvedModuleDependencies) {
            if (unresolved.selector.group == SKIKO_GROUP && fallbackVersion == null) {
                fallbackVersion = unresolved.selector.version
            }
        }
    }
    return fallbackVersion
}

@DisableCachingByDefault(because = "Stages Skiko Windows runtime DLLs alongside native binary output")
internal abstract class StageSkikoNativeRuntimeTask : DefaultTask() {
    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val runtimeArtifacts: ConfigurableFileCollection

    @get:Input
    @get:Optional
    abstract val fallbackRuntimeDir: Property<String>

    // Intentionally @Internal rather than @OutputDirectory so Gradle does not report
    // output directory overlap with KotlinNativeLink's executable or copyComposeResourcesFor*'s subdir.
    @get:Internal
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun stage() {
        val outDir = outputDirectory.get().asFile
        val fallbackDir = fallbackRuntimeDir.orNull?.takeIf { it.isNotBlank() }?.let(::File)
        val staged = stageSkikoWindowsRuntimeFiles(
            artifacts = runtimeArtifacts.files,
            fallbackDir = fallbackDir,
            outputDir = outDir,
            logger = logger
        )
        if (staged.isNotEmpty()) {
            logger.info(
                "Staged Skiko Windows native runtime files into ${outDir.absolutePath}: " +
                    staged.joinToString(", ") { it.name }
            )
        }
    }
}

internal fun stageSkikoWindowsRuntimeFiles(
    artifacts: Iterable<File>,
    fallbackDir: File?,
    outputDir: File,
    logger: Logger? = null
): List<File> {
    val staged = LinkedHashMap<String, File>()

    for (artifact in artifacts) {
        if (!artifact.exists()) continue
        if (staged.size == SKIKO_WINDOWS_RUNTIME_FILES.size) break

        when {
            artifact.isDirectory -> {
                collectRuntimeFilesFromDir(artifact, outputDir, staged, logger)
            }
            artifact.name in SKIKO_WINDOWS_RUNTIME_FILES -> {
                if (artifact.name !in staged) {
                    staged[artifact.name] = copyRuntimeFile(artifact, outputDir.resolve(artifact.name))
                }
            }
            artifact.isFile && (artifact.extension.equals("jar", ignoreCase = true) || artifact.extension.equals("zip", ignoreCase = true)) -> {
                extractRuntimeFilesFromArchive(artifact, outputDir, staged, logger)
            }
        }
    }

    if (staged.size < SKIKO_WINDOWS_RUNTIME_FILES.size && fallbackDir != null && fallbackDir.isDirectory) {
        collectRuntimeFilesFromDir(fallbackDir, outputDir, staged, logger)
    }

    return staged.values.toList()
}

private fun extractRuntimeFilesFromArchive(
    archive: File,
    outputDir: File,
    staged: MutableMap<String, File>,
    logger: Logger?
) {
    runCatching {
        ZipFile(archive).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements() && staged.size < SKIKO_WINDOWS_RUNTIME_FILES.size) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val simpleName = entry.name.substringAfterLast('/').substringAfterLast('\\')
                if (simpleName in SKIKO_WINDOWS_RUNTIME_FILES && simpleName !in staged) {
                    outputDir.mkdirs()
                    val dest = outputDir.resolve(simpleName)
                    val bytes = zip.getInputStream(entry).use { it.readBytes() }
                    writeBytesIfChanged(dest, bytes)
                    staged[simpleName] = dest
                }
            }
        }
    }.onFailure { err ->
        logger?.warn("Failed to inspect Skiko runtime archive '${archive.absolutePath}': ${err.message}")
    }
}

private fun collectRuntimeFilesFromDir(
    dir: File,
    outputDir: File,
    staged: MutableMap<String, File>,
    logger: Logger?
) {
    for (fileName in SKIKO_WINDOWS_RUNTIME_FILES) {
        if (fileName in staged) continue
        val direct = dir.resolve(fileName)
        if (direct.isFile) {
            staged[fileName] = copyRuntimeFile(direct, outputDir.resolve(fileName))
        }
    }
    if (staged.size == SKIKO_WINDOWS_RUNTIME_FILES.size) return

    runCatching {
        dir.walkTopDown()
            .filter { it.isFile && it.name in SKIKO_WINDOWS_RUNTIME_FILES }
            .forEach { file ->
                if (file.name !in staged) {
                    staged[file.name] = copyRuntimeFile(file, outputDir.resolve(file.name))
                }
            }
    }.onFailure { err ->
        logger?.warn("Failed to scan Skiko runtime directory '${dir.absolutePath}': ${err.message}")
    }
}

private fun copyRuntimeFile(src: File, dest: File): File {
    dest.parentFile?.mkdirs()
    if (dest.isFile && dest.length() == src.length() && dest.lastModified() >= src.lastModified()) {
        return dest
    }
    src.copyTo(dest, overwrite = true)
    return dest
}

private fun writeBytesIfChanged(dest: File, bytes: ByteArray) {
    dest.parentFile?.mkdirs()
    if (dest.isFile && dest.length() == bytes.size.toLong() && dest.readBytes().contentEquals(bytes)) {
        return
    }
    dest.writeBytes(bytes)
}
