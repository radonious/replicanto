plugins {
    application
    kotlin("jvm") version "2.4.10"
    kotlin("plugin.jpa") version "2.4.10"
}

repositories {
    mavenCentral()
}

application {
    mainClass.set("io.github.radonious.replicanto.postgres.ReplicaServiceKt")
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    implementation("io.github.radonious:replicanto:0.1.0-SNAPSHOT")
    implementation("org.hibernate.orm:hibernate-core:7.2.1.Final")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    implementation("org.flywaydb:flyway-database-postgresql:11.20.0")
    implementation("org.postgresql:postgresql:42.7.10")
    compileOnly("org.checkerframework:checker-qual:3.52.0")
    runtimeOnly("com.fasterxml.jackson.core:jackson-databind:2.21.0")
    testImplementation(kotlin("test-junit5"))
}

tasks.test {
    useJUnitPlatform()
    filter.excludeTestsMatching("*.DecemberActiveActiveTest")
}

tasks.register<Test>("activeActiveTest") {
    group = "verification"
    description = "Проверяет HTTP-обмен двух процессов на независимых PostgreSQL."
    dependsOn(tasks.installDist)
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform()
    filter.includeTestsMatching("*.DecemberActiveActiveTest")
    val distribution = layout.buildDirectory.dir("install/replicanto-postgres")
    val evidence = layout.buildDirectory.dir("reports/active-active")
    systemProperty("replicanto.test.distribution", distribution.get().asFile.absolutePath)
    systemProperty("replicanto.test.evidence", evidence.get().asFile.absolutePath)
    outputs.dir(evidence)
    outputs.upToDateWhen { false }
}
