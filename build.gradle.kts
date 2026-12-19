import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    base
    kotlin("jvm") version "2.4.10" apply false
    kotlin("plugin.serialization") version "2.4.10" apply false
    kotlin("plugin.jpa") version "2.4.10" apply false
    id("org.jetbrains.dokka") version "2.2.0" apply false
}

group = "io.github.radonious"
version = providers.gradleProperty("replicantoVersion")
    .orElse(providers.gradleProperty("replicantoSnapshotVersion"))
    .get()

subprojects {
    group = rootProject.group
    version = rootProject.version

    repositories {
        mavenCentral()
    }

    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<KotlinJvmProjectExtension> {
            jvmToolchain(25)
        }
    }

    plugins.withId("java-library") {
        extensions.configure<JavaPluginExtension> {
            withSourcesJar()
        }
        tasks.withType<Jar>().configureEach {
            from(rootProject.layout.projectDirectory.file("LICENSE")) {
                into("META-INF")
            }
        }
        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
        }
    }

    plugins.withId("maven-publish") {
        extensions.configure<PublishingExtension> {
            publications.withType<MavenPublication>().configureEach {
                pom {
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
            repositories {
                maven {
                    name = "Verification"
                    url = uri(rootProject.layout.buildDirectory.dir("verification-repository"))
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
        include("gradlew", "gradlew.bat", "gradle/wrapper/**")
        include("replicanto-core/build.gradle.kts", "replicanto-core/src/main/**", "replicanto-core/gradle/abi/**")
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
    dependsOn(":replicanto:dokkaGeneratePublicationHtml")
    from(buildGuides)
    from(project(":replicanto").layout.buildDirectory.dir("dokka/html")) {
        into("api")
    }
    from(springBootExample) {
        into("downloads")
    }
    into(layout.buildDirectory.dir("docs-site"))
}
