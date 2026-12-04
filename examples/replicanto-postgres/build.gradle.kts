plugins {
    application
    `java-library`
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
    api("io.github.radonious:replicanto-hibernate:0.1.0-SNAPSHOT")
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
        .excludeTestsMatching("*.FourReplicaTest")
        .excludeTestsMatching("*.OrSetExchangeBenchmark")
}

fun registerStandTest(taskName: String, testClass: String, reportName: String, summary: String) {
    tasks.register<Test>(taskName) {
        group = "verification"
        description = summary
        dependsOn(tasks.installDist)
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        useJUnitPlatform()
        filter.includeTestsMatching("*.$testClass")
        val distribution = layout.buildDirectory.dir("install/replicanto-postgres")
        val evidence = layout.buildDirectory.dir("reports/$reportName")
        systemProperty("replicanto.test.distribution", distribution.get().asFile.absolutePath)
        systemProperty("replicanto.test.evidence", evidence.get().asFile.absolutePath)
        outputs.dir(evidence)
        outputs.upToDateWhen { false }
    }
}

registerStandTest("activeActiveTest", "DecemberActiveActiveTest", "active-active",
    "Проверяет HTTP-обмен двух процессов на независимых PostgreSQL.")
registerStandTest("fourReplicaTest", "FourReplicaTest", "four-replicas",
    "Проверяет передачу через соседей и сходимость четырёх реплик после разрыва связи.")
registerStandTest("orSetExchangeBenchmark", "OrSetExchangeBenchmark", "or-set-exchange",
    "Сравнивает полный и дельта-обмен OR-Set на четырёх репликах.")

tasks.named<Test>("orSetExchangeBenchmark") {
    systemProperty("replicanto.benchmark.repeats", providers.gradleProperty("benchmarkRepeats").orElse("3").get())
    systemProperty("replicanto.benchmark.seed", providers.gradleProperty("benchmarkSeed").orElse("42").get())
}
