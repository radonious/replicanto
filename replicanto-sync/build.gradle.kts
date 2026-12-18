plugins {
    `java-library`
    `maven-publish`
    kotlin("jvm")
}

group = rootProject.group
version = rootProject.version

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(25)
    explicitApi()
}

dependencies {
    api(project(":"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    testImplementation(kotlin("test-junit5"))
}

tasks.test {
    useJUnitPlatform()
}

java {
    withSourcesJar()
}

tasks.withType<Jar>().configureEach {
    from(rootProject.layout.projectDirectory.file("LICENSE")) { into("META-INF") }
}

publishing {
    publications {
        create<MavenPublication>("sync") {
            from(components["java"])
            pom {
                name.set("Replicanto Sync")
                description.set("Синхронизация CRDT между репликами с выбором снимков и дельт, подтверждением доставки и восстановлением обмена.")
                url.set("https://github.com/radonious/replicanto")
                licenses {
                    license {
                        name.set("MIT")
                        url.set("https://opensource.org/licenses/MIT")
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
