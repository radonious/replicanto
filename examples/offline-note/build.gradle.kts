import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("multiplatform") version "2.4.10"
    kotlin("plugin.serialization") version "2.4.10"
}

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(25)
    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        val main = compilations.getByName("main")
        compilations.create("demo") { associateWith(main) }
    }
    iosArm64 {
        binaries.framework { baseName = "Replicanto" }
    }
    iosSimulatorArm64 {
        binaries.framework { baseName = "Replicanto" }
    }
    if (System.getProperty("os.arch") == "x86_64" && System.getProperty("os.name").startsWith("Mac")) {
        iosX64 {
            binaries.framework { baseName = "Replicanto" }
        }
    }
    sourceSets {
        commonMain {
            kotlin.srcDir("../../replicanto-core/src/main/kotlin")
            dependencies {
                api("org.jetbrains.kotlinx:kotlinx-serialization-core:1.11.0")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
            }
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

group = "io.github.radonious"

val noteServerRuntime by configurations.creating {
    isCanBeConsumed = false
}

dependencies {
    noteServerRuntime("org.postgresql:postgresql:42.7.10")
}

val noteJvmOutput = kotlin.targets.getByName("jvm").compilations.getByName("demo")

tasks.register<JavaExec>("runDesktopNote") {
    classpath = files(noteJvmOutput.output.allOutputs, noteJvmOutput.runtimeDependencyFiles)
    mainClass.set("io.github.radonious.replicanto.editor.DesktopNoteKt")
    standardInput = System.`in`
}

tasks.register<JavaExec>("runNoteServer") {
    classpath = files(noteJvmOutput.output.allOutputs, noteJvmOutput.runtimeDependencyFiles, noteServerRuntime)
    mainClass.set("io.github.radonious.replicanto.editor.NoteServerKt")
}

tasks.register<JavaExec>("verifyOfflineNote") {
    classpath = files(noteJvmOutput.output.allOutputs, noteJvmOutput.runtimeDependencyFiles)
    mainClass.set("io.github.radonious.replicanto.editor.VerifyOfflineNoteKt")
}
