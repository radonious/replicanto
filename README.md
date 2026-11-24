# Replicanto

A Kotlin CRDT library developed as part of a master's thesis.

## Build toolchain

Use Eclipse Temurin JDK 25.0.2+10, Gradle 9.4.1, and Kotlin/JVM 2.4.10 for local development and GitHub Actions. Temurin provides Windows x64 and macOS builds for both Apple Silicon and Intel. [Temurin release](https://github.com/adoptium/temurin25-binaries/releases/tag/jdk-25.0.2%2B10) · [Gradle JVM compatibility](https://docs.gradle.org/current/userguide/compatibility.html#java) · [Kotlin Gradle compatibility](https://kotlinlang.org/docs/gradle-configure-project.html#apply-the-plugin)

### Windows 11 (PowerShell)

```powershell
$env:JAVA_HOME = 'C:\path\to\temurin-25.0.2'
& "$env:JAVA_HOME\bin\java.exe" -version
```

### macOS

```sh
export JAVA_HOME="$(/usr/libexec/java_home -v 25.0.2)"
"$JAVA_HOME/bin/java" -version
```

These commands select the JDK for the current terminal session. Check that the output includes `Temurin-25.0.2+10`.

### Gradle and CI

Run the library checks from the repository root with `.\gradlew.bat build --max-workers=2` on Windows or `sh ./gradlew build --max-workers=2` on macOS. Run the unit tests alone by replacing `build` with `test`.

For GitHub Actions, use `actions/setup-java` with `distribution: temurin` and `java-version-file: .java-version`, then run `sh ./gradlew build`.

### Using a local build

The CRDT implementation goes in `src/main/kotlin`, with unit tests in `src/test/kotlin`. End-to-end scenarios exercise the public API from separate consumer projects. In a sibling Gradle project, add `includeBuild("../replicanto")` to `settings.gradle.kts` and declare a dependency on `io.github.radonious:replicanto:0.1.0-SNAPSHOT`. [Gradle composite builds](https://docs.gradle.org/current/userguide/composite_builds.html)
