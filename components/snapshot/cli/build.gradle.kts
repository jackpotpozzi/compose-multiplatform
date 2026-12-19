plugins {
    kotlin("jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    application
    id("maven-publish")
}

val composeForkVersion = providers.gradleProperty("compose.version").orElse("1.13.0-native2").get()
val composeUpstreamVersion = providers.gradleProperty("compose.upstream.version").orElse("1.13.0").get()
val skikoNativeVersion = providers.gradleProperty("skiko.native.version").orElse("0.156.2-native1").get()
val skikoAwtVersion = providers.gradleProperty("skiko.awt.version").orElse("0.156.1").get()

// Local .m2 publishes 1.13.0-native2 and skiko 0.156.2-native1 for mingwX64/linuxX64 only;
// the JVM CLI resolves transitive Compose/Skiko artifacts against upstream 1.13.0 / 0.156.1.
configurations.configureEach {
    resolutionStrategy.eachDependency {
        val isOwnComponents = requested.group == "org.jetbrains.compose.components"
        if (!isOwnComponents &&
            requested.version == composeForkVersion &&
            requested.group.startsWith("org.jetbrains.compose")
        ) {
            useVersion(composeUpstreamVersion)
            because("CLI targets JVM desktop; map $composeForkVersion to $composeUpstreamVersion")
        } else if (requested.group == "org.jetbrains.skiko" &&
            requested.version == skikoNativeVersion
        ) {
            useVersion(skikoAwtVersion)
            because("CLI targets JVM desktop; map skiko $skikoNativeVersion to $skikoAwtVersion")
        }
    }
}

application {
    mainClass.set("org.jetbrains.compose.snapshot.cli.MainKt")
}

dependencies {
    implementation(project(":snapshot:library"))
    implementation("org.jetbrains.compose.runtime:runtime:$composeUpstreamVersion")
    implementation("org.jetbrains.skiko:skiko-awt:$skikoAwtVersion")
    runtimeOnly("org.jetbrains.skiko:skiko-awt-runtime-all:$skikoAwtVersion")
    testImplementation(kotlin("test"))
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            groupId = "org.jetbrains.compose.components"
            artifactId = "components-snapshot-cli"
            from(components["java"])

            pom {
                name.set("Snapshot CLI for Compose Multiplatform")
                url.set("https://github.com/JetBrains/compose-multiplatform")
                licenses {
                    license {
                        name.set("The Apache License, Version 2.0")
                        url.set("http://www.apache.org/licenses/LICENSE-2.0.txt")
                    }
                }
            }
        }
    }
}
