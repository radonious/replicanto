@file:OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)

plugins {
    `java-library`
    `maven-publish`
    kotlin("jvm") version "2.4.10"
    kotlin("plugin.serialization") version "2.4.10"
    id("org.jetbrains.dokka") version "2.2.0"
}

group = "io.github.radonious"
version = providers.gradleProperty("replicantoVersion")
    .orElse(providers.gradleProperty("replicantoSnapshotVersion"))
    .get()

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(25)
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

java {
    withSourcesJar()
}

tasks.withType<Jar>().configureEach {
    from(layout.projectDirectory.file("LICENSE")) {
        into("META-INF")
    }
}

publishing {
    publications {
        create<MavenPublication>("replicanto") {
            from(components["java"])
            pom {
                name.set("Replicanto")
                description.set("Ядро CRDT для Java и Kotlin. Структуры данных, построение и слияние снимков и дельт.")
                url.set("https://github.com/radonious/replicanto")
                licenses {
                    license {
                        name.set("MIT")
                        url.set("https://opensource.org/license/mit")
                    }
                }
                scm {
                    connection.set("scm:git:https://github.com/radonious/replicanto.git")
                    url.set("https://github.com/radonious/replicanto")
                    tag.set(providers.environmentVariable("GITHUB_SHA"))
                }
            }
        }
    }
    repositories {
        maven {
            name = "Verification"
            url = uri(layout.buildDirectory.dir("verification-repository"))
        }
        providers.gradleProperty("replicantoPackagesRepository").orNull?.let { repositoryPath ->
            maven {
                name = "GitHubPackages"
                url = uri("https://maven.pkg.github.com/$repositoryPath")
                credentials {
                    username = providers.environmentVariable("GITHUB_ACTOR").orNull
                    password = providers.environmentVariable("GITHUB_TOKEN").orNull
                }
            }
        }
    }
}

tasks.test {
    useJUnitPlatform()
}

dokka {
    pluginsConfiguration.html {
        templatesDir.set(layout.projectDirectory.dir("docs/dokka"))
    }
}

val guidesDirectory = layout.buildDirectory.dir("mkdocs")
val buildGuides by tasks.registering(Exec::class) {
    commandLine("mkdocs", "build", "--strict", "--config-file", "docs/mkdocs.yml")
    inputs.dir("docs/guides")
    inputs.dir("docs/theme")
    inputs.dir("examples/quickstart/src/main")
    inputs.file("docs/hooks/snippets.py")
    inputs.files("docs/mkdocs.yml", "docs/requirements.txt")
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
        include("LICENSE", ".java-version", "settings.gradle.kts", "build.gradle.kts", "gradle.properties")
        include("gradlew", "gradlew.bat", "gradle/wrapper/**", "gradle/abi/**", "src/main/**")
        include("replicanto-sync/build.gradle.kts", "replicanto-sync/src/main/**")
        include("replicanto-hibernate/build.gradle.kts", "replicanto-hibernate/src/main/**")
        into("replicanto")
    }
    from("examples") {
        for (example in listOf("replicanto-postgres", "replicanto-spring-boot")) {
            include("$example/README.md", "$example/build.gradle.kts", "$example/settings.gradle.kts")
            include("$example/compose*.yaml", "$example/bin/**", "$example/src/**")
        }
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
    into(layout.buildDirectory.dir("docs-site"))
}
