plugins {
    id("com.android.application") version "9.2.0"
}

repositories {
    google()
    mavenCentral()
}

android {
    namespace = "io.github.radonious.replicanto.editor.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.radonious.replicanto.editor.android"
        minSdk = 33
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        testInstrumentationRunner = "io.github.radonious.replicanto.editor.android.NoteVerification"
    }
}

dependencies {
    implementation("io.github.radonious:replicanto-multiplatform")
}
