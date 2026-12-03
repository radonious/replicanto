rootProject.name = "replicanto-consumer"

if (!providers.gradleProperty("replicantoRepository").isPresent) {
    includeBuild("../..")
}
