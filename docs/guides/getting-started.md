# Быстрый старт

## Подключение через GitHub Packages

Для сборки приложения нужен JDK 25 или новее. Добавьте репозиторий и зависимость в `build.gradle.kts`:

```kotlin
repositories {
    mavenCentral()
    maven {
        url = uri("https://maven.pkg.github.com/radonious/replicanto")
        credentials {
            username = providers.environmentVariable("GITHUB_ACTOR").orNull
            password = providers.environmentVariable("GITHUB_TOKEN").orNull
        }
        content {
            includeModule("io.github.radonious", "replicanto")
        }
    }
}

dependencies {
    implementation("io.github.radonious:replicanto:0.1.0")
}
```

Укажите в `GITHUB_ACTOR` логин GitHub, а в `GITHUB_TOKEN` — классический токен с правом `read:packages`. GitHub Packages требует авторизацию при скачивании даже для публичного пакета. [Документация GitHub о токенах](https://docs.github.com/en/packages/working-with-a-github-packages-registry/working-with-the-gradle-registry#authenticating-to-github-packages)

После успешных проверок в `main` CI обновляет `0.1.0-SNAPSHOT`. Команда `./gradlew --refresh-dependencies build` обновляет зависимости в стороннем проекте. Для воспроизводимой сборки используйте фиксированную версию `0.1.0`, опубликованную по тегу `v0.1.0`.

Одна и та же зависимость работает из Java и Kotlin. В Java вызывайте фабрики кодеков как статические методы, например `OrSetSnapshotJson.forStrings()` и `CrdtSnapshotJson.text()`. Для своего типа данных можно передать реализацию `KSerializer` из Java. [Примеры запуска](https://github.com/radonious/replicanto/tree/main/examples/quickstart) · [Справочник API](https://radonious.github.io/replicanto/api/)

## Подключение исходников

Для локального подключения нужен JDK 25. Разместите приложение и исходники `replicanto/` в соседних папках. В `settings.gradle.kts` приложения подключите сборку:

```kotlin
includeBuild("../replicanto")
```

В `build.gradle.kts` приложения добавьте зависимость:

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("io.github.radonious:replicanto:0.1.0-SNAPSHOT")
}
```

В примере две реплики расходятся, пока обмен остановлен. A удаляет известное добавление, B независимо добавляет тот же элемент. После обмена новый тег B сохраняет элемент на обеих репликах.

## Kotlin

<!-- quick-start:kotlin -->

## Java

<!-- quick-start:java -->

В обоих примерах после первого обмена на двух репликах остаётся `I42`. После второго удаления и повторной доставки старого снимка оба множества пусты. Примеры завершаются без вывода, если все проверки выполнены.

Из корня исходников Replicanto можно собрать и выполнить оба примера через тесты потребителя:

```sh
sh ./gradlew -p examples/quickstart test
```
