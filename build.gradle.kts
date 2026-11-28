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

val jvmDistribution by tasks.registering(Zip::class) {
    group = "distribution"
    description = "Собирает JAR Replicanto с зависимостями для локального подключения."
    archiveFileName.set("replicanto-jvm.zip")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from("LICENSE")
    from("licenses") {
        into("licenses")
    }
    into("libs/replicanto") {
        from(tasks.jar)
        from(configurations.runtimeClasspath)
    }
}

tasks.assemble {
    dependsOn(jvmDistribution)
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
    inputs.dir("consumer/src/main")
    inputs.file("docs-hooks/snippets.py")
    inputs.files("mkdocs.yml", "docs-requirements.txt")
    outputs.dir(guidesDirectory)
}

val springBootExample by tasks.registering(Zip::class) {
    group = "documentation"
    description = "Упаковывает исходники примера Spring Boot и его Gradle-сборок."
    archiveFileName.set("replicanto-spring-boot.zip")
    destinationDirectory.set(layout.buildDirectory.dir("examples"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from(layout.projectDirectory) {
        include("LICENSE", "licenses/**", ".java-version", "settings.gradle.kts", "build.gradle.kts")
        include("gradlew", "gradlew.bat", "gradle/wrapper/**", "src/main/**")
        into("replicanto")
    }
    from("examples") {
        include("*/README.md", "*/build.gradle.kts", "*/settings.gradle.kts")
        include("*/compose*.yaml", "*/bin/**", "*/src/**")
    }
}

tasks.register<Sync>("buildDocumentation") {
    group = "documentation"
    description = "Собирает руководства и справочник API в статический сайт."
    val apiReference = tasks.named("dokkaGeneratePublicationHtml")
    from(buildGuides)
    from(apiReference) {
        into("api")
    }
    from(springBootExample) {
        into("downloads")
    }
    from(jvmDistribution) {
        into("downloads")
    }
    into(layout.buildDirectory.dir("docs-site"))
}
