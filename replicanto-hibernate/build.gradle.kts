plugins {
    `java-library`
    `maven-publish`
    kotlin("jvm")
    kotlin("plugin.jpa")
}

dependencies {
    api(project(":replicanto-sync"))
    api("org.hibernate.orm:hibernate-core:7.2.1.Final")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    compileOnly("org.checkerframework:checker-qual:3.52.0")
    implementation("org.postgresql:postgresql:42.7.10")
    runtimeOnly("com.fasterxml.jackson.core:jackson-databind:2.21.0")
}

publishing {
    publications {
        create<MavenPublication>("hibernate") {
            from(components["java"])
            pom {
                name.set("Replicanto Hibernate")
                description.set("Интеграция CRDT с Hibernate ORM и PostgreSQL. Отслеживание изменений JPA-сущностей и транзакционное хранение состояния.")
            }
        }
    }
}
