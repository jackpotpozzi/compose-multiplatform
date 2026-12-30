import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import java.util.zip.ZipFile
import org.gradle.api.plugins.ExtensionAware
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("multiplatform")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
    id("maven-publish")
}

// Optional comma-separated target subset (e.g. -Pcompose.snapshot.targets=desktop,android,mingwX64,linuxX64).
// When omitted, all targets are enabled.
val enabledTargets: Set<String>? = providers.gradleProperty("compose.snapshot.targets").orNull
    ?.split(',')
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    ?.toSet()
    ?.takeIf { it.isNotEmpty() }

fun isTargetEnabled(name: String): Boolean = enabledTargets == null || name in enabledTargets

val enableDesktop = isTargetEnabled("desktop")
val enableAndroid = isTargetEnabled("android")
val enableIosArm64 = isTargetEnabled("iosArm64")
val enableIosSimulatorArm64 = isTargetEnabled("iosSimulatorArm64")
val enableJs = isTargetEnabled("js")
val enableWasmJs = isTargetEnabled("wasmJs")
val enableMacosArm64 = isTargetEnabled("macosArm64")
val enableMingwX64 = isTargetEnabled("mingwX64")
val enableLinuxX64 = isTargetEnabled("linuxX64")
val enableLinuxArm64 = isTargetEnabled("linuxArm64")
val enableNative = enableIosArm64 || enableIosSimulatorArm64 || enableMacosArm64 || enableMingwX64 || enableLinuxX64 || enableLinuxArm64
val enableWeb = enableJs || enableWasmJs
val enableSkiko = enableDesktop || enableNative || enableWeb

val composeForkVersion = providers.gradleProperty("compose.version").orElse("1.13.0-native2").get()
val composeUpstreamVersion = providers.gradleProperty("compose.upstream.version").orElse("1.13.0").get()
val skikoNativeVersion = providers.gradleProperty("skiko.native.version").orElse("0.156.2-native1").get()
val skikoAwtVersion = providers.gradleProperty("skiko.awt.version").orElse("0.156.1").get()

if (enableAndroid) {
    apply(plugin = "com.android.kotlin.multiplatform.library")
}

// Local .m2 publishes 1.13.0-native2 and skiko 0.156.2-native1 for mingwX64/linuxX64 (and common
// metadata). Non-native-desktop targets (desktop, android, ios, macos, js, wasmJs) resolve against
// upstream 1.13.0 / 0.156.1 while keeping components-* on the fork version.
configurations.configureEach {
    val cfgName = name.lowercase()
    val isNativeDesktop = cfgName.contains("mingw") ||
        cfgName.contains("linux") ||
        cfgName.contains("nativedesktop")
    val isCommonMetadata = cfgName.contains("metadata") &&
        !cfgName.contains("jvm") &&
        !cfgName.contains("desktop") &&
        !cfgName.contains("android") &&
        !cfgName.contains("ios") &&
        !cfgName.contains("macos") &&
        !cfgName.contains("js") &&
        !cfgName.contains("wasm")
    val isNativeMetadata = cfgName.contains("nativemain") || cfgName.contains("nativetest")
    resolutionStrategy.eachDependency {
        val isOwnComponents = requested.group == "org.jetbrains.compose.components"
        val isJvmOnlyCompose = requested.group == "org.jetbrains.compose.desktop" ||
            (requested.group == "org.jetbrains.compose.ui" &&
                (requested.name == "ui-tooling" || requested.name == "ui-test-junit4"))
        if (!isOwnComponents &&
            requested.version == composeForkVersion &&
            requested.group.startsWith("org.jetbrains.compose") &&
            (isJvmOnlyCompose || (!isNativeDesktop && !isCommonMetadata && !isNativeMetadata))
        ) {
            useVersion(composeUpstreamVersion)
            because("Local .m2 publishes $composeForkVersion for mingwX64/linuxX64 only; other targets use $composeUpstreamVersion")
        } else if (requested.group == "org.jetbrains.skiko" &&
            requested.version == skikoNativeVersion &&
            !isNativeDesktop && !isCommonMetadata && !isNativeMetadata
        ) {
            useVersion(skikoAwtVersion)
            because("Local .m2 publishes skiko $skikoNativeVersion for mingwX64/linuxX64 only; other targets use $skikoAwtVersion")
        }
    }
}

configureKotlinCompatibility()

kotlin {
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    if (enableDesktop) {
        jvm("desktop")
    }
    if (enableAndroid) {
        (this as ExtensionAware).extensions.configure<KotlinMultiplatformAndroidLibraryTarget>("android") {
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_11)
            }
            namespace = "org.jetbrains.compose.components.snapshot"
            compileSdk = 37
            minSdk = 24

            withHostTest {
                isIncludeAndroidResources = true
            }
        }
    }
    if (enableIosArm64) {
        iosArm64()
    }
    if (enableIosSimulatorArm64) {
        iosSimulatorArm64()
    }
    if (enableJs) {
        js {
            browser {
                testTask {
                    useKarma { useChromeHeadless() }
                }
            }
            binaries.executable()
        }
    }
    if (enableWasmJs) {
        @OptIn(ExperimentalWasmDsl::class)
        wasmJs {
            compilations.getByName("test").compileTaskProvider.configure {
                // https://youtrack.jetbrains.com/issue/KT-69014
                compilerOptions.freeCompilerArgs.add("-Xwasm-enable-array-range-checks")
            }
            browser {
                testTask {
                    useKarma { useChromeHeadless() }
                }
            }
            binaries.executable()
        }
    }
    if (enableMacosArm64) {
        macosArm64()
    }
    if (enableMingwX64) {
        mingwX64()
    }
    if (enableLinuxX64) {
        linuxX64()
    }
    if (enableLinuxArm64) {
        linuxArm64()
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        all {
            languageSettings {
                optIn("kotlin.RequiresOptIn")
                optIn("kotlin.experimental.ExperimentalNativeApi")
                optIn("androidx.compose.ui.InternalComposeUiApi")
                optIn("androidx.compose.ui.ExperimentalComposeUiApi")
            }
        }
        val nativeSourceSetPrefixes = listOf("native", "apple", "ios", "macos", "mingw", "linux")
        matching { sourceSet -> nativeSourceSetPrefixes.any { sourceSet.name.startsWith(it) } }.configureEach {
            languageSettings {
                optIn("kotlinx.cinterop.ExperimentalForeignApi")
            }
        }

        // Source-set hierarchy:
        // commonMain
        // ├── skikoMain (desktopMain, nativeMain -> nativeDesktopMain -> [mingwMain, linuxMain], appleMain, webMain)
        // └── androidMain

        val commonMain = getByName("commonMain") {
            dependencies {
                implementation(libs.compose.runtime)
                implementation(libs.compose.ui)
                implementation(libs.compose.foundation)
                implementation(libs.kotlinx.coroutines.core)
            }
        }
        val commonTest = getByName("commonTest") {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
            }
        }
        if (enableAndroid) {
            getByName("androidMain") {
                dependencies {
                    implementation(libs.androidx.activity.compose)
                    implementation("androidx.core:core-ktx:1.20.0")
                    implementation(libs.compose.ui)
                }
            }
            getByName("androidHostTest") {
                dependencies {
                    implementation("org.robolectric:robolectric:4.18.1")
                    implementation("junit:junit:4.13.2")
                    implementation(libs.compose.material3)
                }
            }
        }
        if (enableSkiko) {
            val skikoMain = create("skikoMain") {
                dependsOn(commonMain)
                dependencies {
                    implementation("org.jetbrains.skiko:skiko:$skikoNativeVersion")
                    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
                    implementation("androidx.lifecycle:lifecycle-viewmodel:2.11.0")
                    implementation("androidx.lifecycle:lifecycle-viewmodel-savedstate:2.11.0")
                    implementation("androidx.navigationevent:navigationevent:1.0.1")
                }
            }
            val skikoTest = create("skikoTest") {
                dependsOn(commonTest)
            }
            if (enableDesktop) {
                getByName("desktopMain") {
                    dependsOn(skikoMain)
                }
                getByName("desktopTest") {
                    dependsOn(skikoTest)
                    dependencies {
                        implementation(compose.desktop.currentOs)
                        implementation(libs.compose.material3)
                        implementation("junit:junit:4.13.2")
                    }
                }
            }
            if (enableNative) {
                val nativeMain = getByName("nativeMain") {
                    dependsOn(skikoMain)
                }
                val nativeTest = getByName("nativeTest") {
                    dependsOn(skikoTest)
                }
                if (enableMingwX64 || enableLinuxX64 || enableLinuxArm64) {
                    val nativeDesktopMain = create("nativeDesktopMain") {
                        dependsOn(nativeMain)
                    }
                    val nativeDesktopTest = create("nativeDesktopTest") {
                        dependsOn(nativeTest)
                    }
                    if (enableMingwX64) {
                        getByName("mingwMain") {
                            dependsOn(nativeDesktopMain)
                        }
                        getByName("mingwTest") {
                            dependsOn(nativeDesktopTest)
                        }
                    }
                    if (enableLinuxX64 || enableLinuxArm64) {
                        getByName("linuxMain") {
                            dependsOn(nativeDesktopMain)
                        }
                        getByName("linuxTest") {
                            dependsOn(nativeDesktopTest)
                        }
                    }
                }
            }
            if (enableWeb) {
                val webMain = maybeCreate("webMain")
                webMain.dependsOn(skikoMain)
                val webTest = maybeCreate("webTest")
                webTest.dependsOn(skikoTest)
            }
        }
    }
}

configureMavenPublication(
    groupId = "org.jetbrains.compose.components",
    artifactId = "components-snapshot",
    name = "Snapshot and Headless Capture for Compose Multiplatform"
)

abstract class StageMingwSkikoRuntimeTask : DefaultTask() {
    @get:InputFiles
    abstract val runtimeJars: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun stage() {
        val out = outputDir.get().asFile
        out.mkdirs()
        val wanted = setOf("skiko-native-windows-x64.dll", "icudtl.dat")
        for (jar in runtimeJars.files) {
            if (!jar.isFile) continue
            ZipFile(jar).use { zip ->
                for (name in wanted) {
                    val entry = zip.getEntry(name) ?: continue
                    val target = File(out, name)
                    zip.getInputStream(entry).use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
        }
    }
}

if (enableMingwX64) {
    val skikoMingwRuntime = configurations.create("skikoMingwTestRuntime") {
        isCanBeConsumed = false
        isCanBeResolved = true
        isTransitive = false
    }
    dependencies {
        add(skikoMingwRuntime.name, "org.jetbrains.skiko:skiko-mingwx64-runtime-windows-x64:$skikoNativeVersion")
    }
    val stageMingwSkikoTestRuntime = tasks.register<StageMingwSkikoRuntimeTask>("stageMingwSkikoTestRuntime") {
        runtimeJars.from(skikoMingwRuntime)
        outputDir.set(layout.buildDirectory.dir("bin/mingwX64/debugTest"))
    }
    tasks.matching { it.name == "mingwX64Test" || it.name == "linkDebugTestMingwX64" }.configureEach {
        dependsOn(stageMingwSkikoTestRuntime)
    }
}

tasks.withType<Test>().matching { it.name == "testAndroidHostTest" }.configureEach {
    // Required by Robolectric on JDK 25+ to initialize Android's FileDescriptor internals.
    jvmArgs("--add-exports=java.base/jdk.internal.access=ALL-UNNAMED")
}
