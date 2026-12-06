rootProject.name = "replicanto-spring-boot"

if (!providers.gradleProperty("replicantoRepository").isPresent) {
    val library = file("../replicanto")
    includeBuild(if (library.resolve("settings.gradle.kts").isFile) library else file("../.."))
}

includeBuild("../replicanto-postgres") {
    dependencySubstitution {
        substitute(module("io.github.radonious:replicanto-postgres")).using(project(":"))
    }
}
