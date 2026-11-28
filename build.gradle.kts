@file:OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)

plugins {
    `java-library`
    kotlin("jvm") version "2.4.10"
    kotlin("plugin.serialization") version "2.4.10"
    id("org.jetbrains.dokka") version "2.2.0"
}

group = "io.github.radonious"
version = "0.1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(25)
    abiValidation()
    explicitApi()
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    testImplementation(kotlin("test-junit5"))
}

tasks.test {
    useJUnitPlatform()
}

dokka {
    pluginsConfiguration.html {
        templatesDir.set(layout.projectDirectory.dir("dokka-templates"))
    }
}

val guidesDirectory = layout.buildDirectory.dir("mkdocs")
val buildGuides by tasks.registering(Exec::class) {
    commandLine("mkdocs", "build", "--strict")
    inputs.dir("docs")
    inputs.dir("docs-theme")
    inputs.files("mkdocs.yml", "docs-requirements.txt")
    outputs.dir(guidesDirectory)
}

tasks.register<Sync>("buildDocumentation") {
    group = "documentation"
    description = "Собирает руководства и справочник API в статический сайт."
    val apiReference = tasks.named("dokkaGeneratePublicationHtml")
    from(buildGuides)
    from(apiReference) {
        into("api")
    }
    into(layout.buildDirectory.dir("docs-site"))
}
