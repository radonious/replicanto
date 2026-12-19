plugins {
    application
    `java-library`
    kotlin("jvm") version "2.4.10"
    kotlin("plugin.jpa") version "2.4.10"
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

application {
    mainClass.set("io.github.radonious.replicanto.postgres.ReplicaServiceKt")
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    val replicantoVersion = providers.gradleProperty("replicantoVersion").getOrElse("0.1.0-SNAPSHOT")
    implementation("io.github.radonious:replicanto:$replicantoVersion")
    api("io.github.radonious:replicanto-hibernate:$replicantoVersion")
    implementation("org.hibernate.orm:hibernate-core:7.2.1.Final")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    implementation("org.flywaydb:flyway-database-postgresql:11.20.0")
    implementation("org.postgresql:postgresql:42.7.10")
    compileOnly("org.checkerframework:checker-qual:3.52.0")
    runtimeOnly("com.fasterxml.jackson.core:jackson-databind:2.21.0")
    testImplementation(kotlin("test-junit5"))
    testImplementation("org.liquibase:liquibase-core:4.33.0")
}

tasks.test {
    useJUnitPlatform()
    filter.excludeTestsMatching("*.DecemberActiveActiveTest")
        .excludeTestsMatching("*.ChainBenchmark")
        .excludeTestsMatching("*.ChainSmokeTest")
        .excludeTestsMatching("*.FourReplicaTest")
        .excludeTestsMatching("*.OrSetExchangeBenchmark")
        .excludeTestsMatching("*.PeerSyncPostgresTest")
        .excludeTestsMatching("*.BuiltInSyncPostgresTest")
        .excludeTestsMatching("*.SingleNodeBenchmark")
        .excludeTestsMatching("*.SingleNodeBenchmarkTest")
}

tasks.register<Test>("syncIntegrationTest") {
    group = "verification"
    description = "Проверяет переиспользуемый обмен и миграции адаптера в PostgreSQL."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform()
    filter.includeTestsMatching("*.PeerSyncPostgresTest")
        .includeTestsMatching("*.BuiltInSyncPostgresTest")
        .includeTestsMatching("*.SingleNodeBenchmarkTest")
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

// Одноузловое измерение использует одинаковую сущность и не запускает транспорт.
tasks.register<Test>("singleNodeBenchmark") {
    group = "verification"
    description = "Сравнивает обычное множество Hibernate и OR-Set без сетевого обмена."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform()
    filter.includeTestsMatching("*.SingleNodeBenchmark")
    val evidence = layout.buildDirectory.dir("reports/single-node-benchmark")
    systemProperty("replicanto.test.evidence", evidence.get().asFile.absolutePath)
    systemProperty("replicanto.baseline.initial", providers.gradleProperty("baselineInitialSize").orElse("16").get())
    systemProperty("replicanto.baseline.warmup", providers.gradleProperty("baselineWarmup").orElse("100").get())
    systemProperty("replicanto.baseline.writes", providers.gradleProperty("baselineWrites").orElse("1000").get())
    systemProperty("replicanto.baseline.repeats", providers.gradleProperty("baselineRepeats").orElse("3").get())
    systemProperty("replicanto.baseline.seed", providers.gradleProperty("baselineSeed").orElse("42").get())
    systemProperty("replicanto.baseline.version", providers.gradleProperty("replicantoVersion").orElse("0.1.0-SNAPSHOT").get())
    outputs.dir(evidence)
    outputs.upToDateWhen { false }
}

for (taskName in listOf("chainBenchmark", "chainSmokeTest")) {
    tasks.register<Test>(taskName) {
        group = "verification"
        description = "Запускает цепочку OR-Set с независимыми PostgreSQL и фоновым HTTP-обменом."
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        useJUnitPlatform()
        filter.includeTestsMatching("*." + taskName.replaceFirstChar { it.uppercase() })
        if (taskName == "chainBenchmark") {
            systemProperties(providers.gradlePropertiesPrefixedBy("chain.").get())
        }
        val evidence = layout.buildDirectory.dir("reports/$taskName")
        systemProperty("replicanto.test.evidence", evidence.get().asFile.absolutePath)
        outputs.dir(evidence)
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("Каждый прогон измеряется заново") { true }
    }
}
