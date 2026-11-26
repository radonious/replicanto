rootProject.name = "replicanto-consumer"

val library = file("../replicanto")
includeBuild(if (library.resolve("settings.gradle.kts").isFile) library else file(".."))
