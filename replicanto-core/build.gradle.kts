@file:OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)

plugins {
    `java-library`
    `maven-publish`
    kotlin("jvm")
    kotlin("plugin.serialization")
    id("org.jetbrains.dokka")
}

kotlin {
    abiValidation {
        referenceDumpDir.set(layout.projectDirectory.dir("gradle/abi"))
    }
    explicitApi()
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    testImplementation(kotlin("test-junit5"))
}

publishing {
    publications {
        create<MavenPublication>("replicanto") {
            from(components["java"])
            pom {
                name.set("Replicanto")
                description.set("Ядро CRDT для Java и Kotlin. Структуры данных, построение и слияние снимков и дельт.")
            }
        }
    }
}

dokka {
    pluginsConfiguration.html {
        templatesDir.set(rootProject.layout.projectDirectory.dir("docs/dokka"))
    }
}
