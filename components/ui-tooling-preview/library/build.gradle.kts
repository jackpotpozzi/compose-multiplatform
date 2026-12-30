import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import org.gradle.api.plugins.ExtensionAware
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    kotlin("multiplatform")
    id("maven-publish")
}

val enabledTargets: Set<String>? = providers.gradleProperty("compose.preview.targets").orNull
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

kotlin {
    if (enableDesktop) {
        jvm("desktop")
    }
    if (enableAndroid) {
        (this as ExtensionAware).extensions.configure<KotlinMultiplatformAndroidLibraryTarget>("android") {
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_11)
            }
            namespace = "org.jetbrains.compose.ui.tooling.preview"
            compileSdk = 37
            minSdk = 23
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
            }
        }
    }
    if (enableWasmJs) {
        @OptIn(ExperimentalWasmDsl::class)
        wasmJs {
            browser {
            }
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
        val commonMain by getting

        if (enableAndroid) {
            getByName("androidMain").dependencies {
                api(libs.androidx.ui.tooling.preview)
            }
        }

        val nonAndroidMain by creating {
            dependsOn(commonMain)
        }

        if (enableIosArm64 || enableIosSimulatorArm64 || enableMacosArm64) {
            getByName("appleMain").dependsOn(nonAndroidMain)
        }

        if (enableMingwX64) {
            getByName("mingwMain").dependsOn(nonAndroidMain)
        }

        if (enableLinuxX64 || enableLinuxArm64) {
            getByName("linuxMain").dependsOn(nonAndroidMain)
        }

        if (enableDesktop) {
            getByName("desktopMain").dependsOn(nonAndroidMain)
        }

        if (enableJs) {
            getByName("jsMain").dependsOn(nonAndroidMain)
        }

        if (enableWasmJs) {
            getByName("wasmJsMain").dependsOn(nonAndroidMain)
        }
    }
}

configureMavenPublication(
    groupId = "org.jetbrains.compose.components",
    artifactId = "components-ui-tooling-preview",
    name = "Experimental Compose Multiplatform tooling library API. This library provides the API required to declare " +
            "@Preview composables in user apps."
)
