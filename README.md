# Replicanto

Библиотека CRDT на Kotlin/JVM для репликации данных.

[Руководства и справочник API](https://radonious.github.io/replicanto/) · [Локальная сборка документации](docs/guides/contributing/documentation.md)

## Инструменты сборки

Для локальной сборки и GitHub Actions используются Eclipse Temurin JDK 25.0.2+10, Gradle 9.4.1 и Kotlin/JVM 2.4.10. Temurin доступен для Windows x64 и macOS на Apple Silicon и Intel. [Релиз Temurin](https://github.com/adoptium/temurin25-binaries/releases/tag/jdk-25.0.2%2B10) · [Совместимость Gradle с Java](https://docs.gradle.org/current/userguide/compatibility.html#java) · [Совместимость Kotlin с Gradle](https://kotlinlang.org/docs/gradle-configure-project.html#apply-the-plugin)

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

Команды задают `JAVA_HOME` для текущего сеанса терминала. Проверьте, что в выводе `java -version` есть `Temurin-25.0.2+10`.

### Сборка и тесты

Текущий JVM-артефакт требует Java 25 или новее. Для Java 25 собран байткод версии 69, а потребитель прошёл проверку на Temurin 25.

Запустите сборку из корня репозитория. На Windows используйте `.\gradlew.bat build --max-workers=2`, на macOS — `sh ./gradlew build --max-workers=2`. Для запуска только модульных тестов замените `build` на `test`.

В GitHub Actions `actions/setup-java` выбирает Temurin по файлу `.java-version`. Wrapper выполняет `build checkKotlinAbi` и запускает тесты независимой сборки-потребителя. При изменении публичного API сравните эталон в `gradle/abi/replicanto.api` с выводом `updateKotlinAbi` и проверьте клиентские примеры. [Конфигурация GitHub Actions](.github/workflows/jvm-tests.yml)

### Подключение

Для отдельных проектов используйте GitHub Packages. CI обновляет SNAPSHOT после проверок в `main` и публикует фиксированные версии по тегам `v*`. [Настройка зависимости](https://radonious.github.io/replicanto/getting-started/#github-packages)

### Подключение исходников

Реализация CRDT находится в `src/main/kotlin`, модульные тесты — в `src/test/kotlin`. Сквозные сценарии проверяют публичный API библиотеки из отдельных проектов. Чтобы подключить Replicanto в соседнем Gradle-проекте, добавьте `includeBuild("../replicanto")` в `settings.gradle.kts` и объявите зависимость `io.github.radonious:replicanto:0.1.0-SNAPSHOT`. [Составные сборки Gradle](https://docs.gradle.org/current/userguide/composite_builds.html)

```kotlin
// settings.gradle.kts соседнего проекта
includeBuild("../replicanto")
```

```kotlin
// build.gradle.kts проекта-потребителя
repositories {
    mavenCentral()
}

dependencies {
    implementation("io.github.radonious:replicanto:0.1.0-SNAPSHOT")
}
```

### Kotlin

Используйте тот же ID реплики, который назначило приложение, и восстановите полный снимок до первой записи. В примере исходный JSON содержит удалённую метку `(A, 1)`. После восстановления следующая запись получает `(A, 2)`. [Проверка потребителя](examples/quickstart/src/test/kotlin/io/github/radonious/replicanto/consumer/KotlinConsumerTest.kt) · [Сохранённый снимок v1](examples/quickstart/src/test/resources/orset-v1-removed-a1.json)

```kotlin
import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetSnapshotJson
import java.io.File

fun main(args: Array<String>) {
    val saved = File(args.single()).readText()
    val json = OrSetSnapshotJson.forStrings()
    val a = OrSet<String>("A")
    a.merge(json.decode(saved))

    a.add("I99")
    val written = json.encode(a.snapshot())
    a.merge(json.decode(saved))
    check(a.read() == setOf("I99"))
    println(written)
}
```

### Java

Фабрика `OrSetSnapshotJson.forStrings()` возвращает кодек со строковым параметром типа. Для других типов используйте конструктор с собственным `KSerializer<E>`. [Проверка потребителя](examples/quickstart/src/test/java/io/github/radonious/replicanto/consumer/JavaConsumerTest.java)

```java
import io.github.radonious.replicanto.OrSet;
import io.github.radonious.replicanto.OrSetSnapshotJson;

import java.util.Set;

class Example {
    public static void main(String[] args) {
        OrSetSnapshotJson<String> json = OrSetSnapshotJson.forStrings();
        OrSet<String> a = new OrSet<>("A");
        OrSet<String> b = new OrSet<>("B");

        a.add("I42");
        String old = json.encode(a.snapshot());
        b.merge(json.decode(old));
        Set<String> visible = b.read();

        b.remove("I42");
        a.merge(json.decode(json.encode(b.snapshot())));
        a.merge(json.decode(old));
        System.out.println(visible);  // [I42]
        System.out.println(a.read()); // []
    }
}
```

Из корня `replicanto/` запустите оба потребительских теста через `sh ./gradlew -p examples/quickstart test --max-workers=2`. Директория `examples/quickstart/` содержит собственную Gradle-сборку. В CI она копируется рядом с `replicanto/` для проверки подключения из соседнего проекта.
