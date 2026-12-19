pluginManagement {
    val nativeLocalRepo = file(
        System.getenv("COMPOSE_NATIVE_LOCAL_REPO")
            ?: System.getenv("LOCAL_M2")
            ?: rootDir.resolve("../../.m2").canonicalPath
    )

    repositories {
        maven(nativeLocalRepo.toURI())
        google()
        mavenCentral {
            url = uri("https://cache-redirector.jetbrains.com/maven-central")
        }
        maven("https://packages.jetbrains.team/maven/p/cmp/dev")
        gradlePluginPortal()
        if (extra["compose.useMavenLocal"] == "true") {
            mavenLocal()
        }
    }

    plugins {
        kotlin("jvm").version(extra["kotlin.version"] as String)
        kotlin("multiplatform").version(extra["kotlin.version"] as String)
        id("org.jetbrains.kotlin.plugin.compose").version(extra["kotlin.version"] as String)
        id("org.jetbrains.compose").version(extra["compose.version"] as String)
        id("com.android.library").version(extra["agp.version"] as String)
        id("com.android.kotlin.multiplatform.library").version(extra["agp.version"] as String)
        id("org.jetbrains.kotlinx.binary-compatibility-validator").version("0.17.0")
    }

    val gradlePluginDir = rootDir.resolve("../gradle-plugins")
    if (gradlePluginDir.exists()) {
        includeBuild(gradlePluginDir)
    }
}

dependencyResolutionManagement {
    val nativeLocalRepo = file(
        System.getenv("COMPOSE_NATIVE_LOCAL_REPO")
            ?: System.getenv("LOCAL_M2")
            ?: rootDir.resolve("../../.m2").canonicalPath
    )

    repositories {
        maven(nativeLocalRepo.toURI())
        if (extra["compose.useMavenLocal"] == "true") {
            mavenLocal() // mavenLocal should be the first to get the correct version of skiko during a local build.
        }
        google()
        mavenCentral {
            url = uri("https://cache-redirector.jetbrains.com/maven-central")
        }
        maven("https://packages.jetbrains.team/maven/p/cmp/dev")
    }

    versionCatalogs {
        create("libs") {
            version("compose", extra["compose.version"].toString())
            if (extra.has("compose.material3.version")) {
                version("material3", extra["compose.material3.version"].toString())
            }
        }
    }
}

include(":SplitPane:library")
include(":SplitPane:demo")
include(":AnimatedImage:library")
include(":AnimatedImage:demo")
include(":resources:library")
include(":resources:demo:androidApp")
include(":resources:demo:desktopApp")
include(":resources:demo:shared")
include(":ui-tooling-preview:library")
include(":ui-tooling-preview:demo:desktopApp")
include(":ui-tooling-preview:demo:shared")
include(":snapshot:library")
include(":snapshot:cli")
