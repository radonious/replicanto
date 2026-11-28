plugins {
    java
    kotlin("jvm") version "2.4.10"
}

repositories {
    mavenCentral()
    providers.gradleProperty("replicantoRepository").orNull?.let { repositoryLocation ->
        maven {
            url = uri(repositoryLocation)
            content {
                includeModule("io.github.radonious", "replicanto")
            }
            if (url.host == "maven.pkg.github.com") {
                credentials {
                    username = providers.environmentVariable("GITHUB_ACTOR").orNull
                    password = providers.environmentVariable("GITHUB_TOKEN").orNull
                }
            }
        }
    }
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    val replicantoVersion = providers.gradleProperty("replicantoVersion").getOrElse("0.1.0-SNAPSHOT")
    implementation("io.github.radonious:replicanto:$replicantoVersion")
    testImplementation(kotlin("test-junit5"))
}

tasks.test {
    useJUnitPlatform()
}
