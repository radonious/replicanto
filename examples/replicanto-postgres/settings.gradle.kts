rootProject.name = "replicanto-postgres"

if (!providers.gradleProperty("replicantoRepository").isPresent) {
    val library = file("../replicanto")
    includeBuild(if (library.resolve("settings.gradle.kts").isFile) library else file("../.."))
}
