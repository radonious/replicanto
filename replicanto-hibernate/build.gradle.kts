plugins {
    `java-library`
    `maven-publish`
    kotlin("jvm")
    kotlin("plugin.jpa") version "2.4.10"
}

group = rootProject.group
version = rootProject.version

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    api(project(":replicanto-sync"))
    api("org.hibernate.orm:hibernate-core:7.2.1.Final")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    compileOnly("org.checkerframework:checker-qual:3.52.0")
    implementation("org.postgresql:postgresql:42.7.10")
    runtimeOnly("com.fasterxml.jackson.core:jackson-databind:2.21.0")
}

java {
    withSourcesJar()
}

tasks.withType<Jar>().configureEach {
    from(rootProject.layout.projectDirectory.file("LICENSE")) { into("META-INF") }
}

publishing {
    publications {
        create<MavenPublication>("hibernate") {
            from(components["java"])
            pom {
                name.set("Replicanto Hibernate")
                description.set("Интеграция CRDT с Hibernate ORM и PostgreSQL. Отслеживание изменений JPA-сущностей и транзакционное хранение состояния.")
                url.set("https://github.com/radonious/replicanto")
                licenses {
                    license {
                        name.set("MIT")
                        url.set("https://opensource.org/licenses/MIT")
                    }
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
