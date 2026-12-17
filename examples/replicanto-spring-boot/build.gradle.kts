plugins {
    java
    id("org.springframework.boot") version "4.0.10"
}

repositories {
    mavenCentral()
    providers.gradleProperty("replicantoRepository").orNull?.let { repositoryLocation ->
        maven {
            url = uri(repositoryLocation)
            content {
                includeModule("io.github.radonious", "replicanto")
                includeModule("io.github.radonious", "replicanto-sync")
                includeModule("io.github.radonious", "replicanto-hibernate")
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

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

dependencies {
    val replicantoVersion = providers.gradleProperty("replicantoVersion").getOrElse("0.1.0-SNAPSHOT")
    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.0.10"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("io.github.radonious:replicanto-hibernate:$replicantoVersion")
    implementation("io.github.radonious:replicanto-postgres:0.1.0-SNAPSHOT")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")
}

dependencies {
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}
