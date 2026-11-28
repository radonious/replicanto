plugins {
    java
    kotlin("jvm") version "2.4.10"
}

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    implementation(fileTree("libs/replicanto") { include("*.jar") })
    testImplementation(kotlin("test-junit5"))
}

tasks.test {
    useJUnitPlatform()
}
