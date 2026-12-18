plugins {
    `java-library`
    `maven-publish`
    kotlin("jvm")
}

kotlin {
    explicitApi()
}

dependencies {
    api(project(":replicanto"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    testImplementation(kotlin("test-junit5"))
}

publishing {
    publications {
        create<MavenPublication>("sync") {
            from(components["java"])
            pom {
                name.set("Replicanto Sync")
                description.set("Синхронизация CRDT между репликами с выбором снимков и дельт, подтверждением доставки и восстановлением обмена.")
            }
        }
    }
}
