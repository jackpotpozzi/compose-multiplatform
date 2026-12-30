import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import kotlinx.validation.ExperimentalBCVApi
import org.gradle.api.plugins.ExtensionAware
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("multiplatform")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
    id("maven-publish")
    id("org.jetbrains.kotlinx.binary-compatibility-validator")
}

// Optional comma-separated target subset (e.g. -Pcompose.resources.targets=mingwX64,linuxX64)
// so local native-desktop publishing works against partial Compose core builds in .m2.
// When omitted, all targets are configured identically to upstream.
val enabledTargets: Set<String>? = providers.gradleProperty("compose.resources.targets").orNull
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

if (enableAndroid) {
    apply(plugin = "com.android.kotlin.multiplatform.library")
}

configureKotlinCompatibility()

kotlin {
    if (enableDesktop) {
        jvm("desktop")
    }
    if (enableAndroid) {
        (this as ExtensionAware).extensions.configure<KotlinMultiplatformAndroidLibraryTarget>("android") {
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_11)
            }
            namespace = "org.jetbrains.compose.components.resources"
            compileSdk = 37
            minSdk = 23

            androidResources.enable = true

            optimization {
                consumerKeepRules.apply {
                    publish = true
                    file("consumer-rules.pro")
                }
            }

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
                optIn("kotlinx.cinterop.ExperimentalForeignApi")
                optIn("kotlin.experimental.ExperimentalNativeApi")
                optIn("org.jetbrains.compose.resources.InternalResourceApi")
                optIn("org.jetbrains.compose.resources.ExperimentalResourceApi")
            }
        }

        //          common
        //       ┌────┴────┐
        //    skiko       blocking
        //      │      ┌─────┴────────┐
        //  ┌───┴───┬──│────────┐     │
        //  │      native       │ jvmAndAndroid
        //  │    ┌───┴───┐      │   ┌───┴───┐
        // web   ios    macos   desktop    android

        val commonMain by getting {
            dependencies {
                implementation(libs.compose.runtime)
                implementation(libs.compose.foundation)
                implementation(libs.kotlinx.coroutines.core)
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
                implementation(libs.compose.material3)
                implementation(libs.compose.ui.test)
            }
        }
        val blockingMain by creating {
            dependsOn(commonMain)
        }
        val blockingTest by creating {
            dependsOn(commonTest)
        }
        val skikoMain by creating {
            dependsOn(commonMain)
        }
        val skikoTest by creating {
            dependsOn(commonTest)
        }
        if (enableDesktop || enableAndroid) {
            val jvmAndAndroidMain by creating {
                dependsOn(blockingMain)
            }
            val jvmAndAndroidTest by creating {
                dependsOn(blockingTest)
            }
            if (enableDesktop) {
                val desktopMain by getting {
                    dependsOn(skikoMain)
                    dependsOn(jvmAndAndroidMain)
                }
                val desktopTest by getting {
                    dependsOn(skikoTest)
                    dependsOn(jvmAndAndroidTest)
                    dependencies {
                        implementation(compose.desktop.currentOs)
                    }
                }
            }
            if (enableAndroid) {
                val androidMain by getting {
                    dependsOn(jvmAndAndroidMain)
                    dependencies {
                        //it will be called only in android instrumented tests where the library should be available
                        compileOnly(libs.androidx.test.monitor)
                    }
                }
                val androidHostTest by getting {
                    dependsOn(jvmAndAndroidTest)
                    dependencies {
                        implementation(libs.robolectric)
                        implementation(libs.androidx.compose.ui.test.manifest)
                        implementation(libs.androidx.compose.ui.test.junit4)
                    }
                }
            }
        }
        if (enableIosArm64 || enableIosSimulatorArm64 || enableMacosArm64 || enableMingwX64 || enableLinuxX64 || enableLinuxArm64) {
            val nativeMain by getting {
                dependsOn(skikoMain)
                dependsOn(blockingMain)
            }
            val nativeTest by getting {
                dependsOn(skikoTest)
                dependsOn(blockingTest)
            }
            if (enableMingwX64 || enableLinuxX64 || enableLinuxArm64) {
                val nativeDesktopMain by creating {
                    dependsOn(nativeMain)
                }
                val nativeDesktopTest by creating {
                    dependsOn(nativeTest)
                }
                if (enableMingwX64) {
                    val mingwMain by getting {
                        dependsOn(nativeDesktopMain)
                    }
                    val mingwTest by getting {
                        dependsOn(nativeDesktopTest)
                    }
                }
                if (enableLinuxX64 || enableLinuxArm64) {
                    val linuxMain by getting {
                        dependsOn(nativeDesktopMain)
                    }
                    val linuxTest by getting {
                        dependsOn(nativeDesktopTest)
                    }
                }
            }
        }
        if (enableJs || enableWasmJs) {
            val webMain by getting {
                dependsOn(skikoMain)
                dependencies {
                    implementation(libs.kotlinx.browser)
                }
            }
            val webTest by getting {
                dependsOn(skikoTest)
            }
        }
    }
}

configureMavenPublication(
    groupId = "org.jetbrains.compose.components",
    artifactId = "components-resources",
    name = "Resources for Compose JB"
)

apiValidation {
    @OptIn(ExperimentalBCVApi::class)
    klib { enabled = true }
    nonPublicMarkers.add("org.jetbrains.compose.resources.InternalResourceApi")
}

//utility task to generate CLDRPluralRuleLists.kt file by 'CLDRPluralRules/plurals.xml'
tasks.register<GeneratePluralRuleListsTask>("generatePluralRuleLists") {
    val projectDir = project.layout.projectDirectory
    pluralsFile = projectDir.file("CLDRPluralRules/plurals.xml")
    outputFile = projectDir.file("src/commonMain/kotlin/org/jetbrains/compose/resources/plural/CLDRPluralRuleLists.kt")
    samplesOutputFile = projectDir.file("src/commonTest/kotlin/org/jetbrains/compose/resources/CLDRPluralRuleLists.test.kt")
}

tasks {
    if (enableDesktop) {
        val desktopTestProcessResources =
            named<ProcessResources>("desktopTestProcessResources")

        withType<Test> {
            dependsOn(desktopTestProcessResources)
            environment("RESOURCES_PATH", desktopTestProcessResources.map { it.destinationDir.absolutePath }.get())
        }
    }

    withType<Test>().matching { it.name == "testAndroidHostTest" }.configureEach {
        // Required by Robolectric on JDK 25+ to initialize Android's FileDescriptor internals.
        jvmArgs("--add-exports=java.base/jdk.internal.access=ALL-UNNAMED")
    }
}
