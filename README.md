# Replicanto

**Репликация данных с помощью CRDT для Java и Kotlin.**

Реплики могут менять данные независимо и объединять правки после восстановления связи. Библиотека предоставляет множества, счётчики, регистр и реплицируемый текст с JSON-снимками для хранения и обмена.

[![JVM CI](https://github.com/radonious/replicanto/actions/workflows/jvm-tests.yml/badge.svg?branch=main)](https://github.com/radonious/replicanto/actions/workflows/jvm-tests.yml)
[![Версия 0.1.0](https://img.shields.io/badge/version-0.1.0-2867B2)](https://github.com/radonious/replicanto/tree/v0.1.0)
[![JDK 25](https://img.shields.io/badge/JDK-25%2B-5C4EE5)](https://radonious.github.io/replicanto/getting-started/)
[![Лицензия MIT](https://img.shields.io/badge/license-MIT-288348)](LICENSE)

[Быстрый старт](https://radonious.github.io/replicanto/getting-started/) · [Справочник API](https://radonious.github.io/replicanto/api/) · [Hibernate и Spring Boot](https://radonious.github.io/replicanto/integrations/hibernate/)

## Подключение

Добавьте в `build.gradle.kts` приложения. Понадобятся JDK 25 или новее, ваш логин GitHub в `GITHUB_ACTOR` и классический токен с правом `read:packages` в `GITHUB_TOKEN`. [Руководство по подключению](https://radonious.github.io/replicanto/getting-started/)

```kotlin
repositories {
    mavenCentral()
    maven {
        url = uri("https://maven.pkg.github.com/radonious/replicanto")
        content { includeModule("io.github.radonious", "replicanto") }
        credentials {
            username = providers.environmentVariable("GITHUB_ACTOR").orNull
            password = providers.environmentVariable("GITHUB_TOKEN").orNull
        }
    }
}

dependencies {
    implementation("io.github.radonious:replicanto:0.1.0")
}
```

## Первый обмен

Каждая реплика использует свой ID. Здесь реплика B получает JSON-снимок множества от реплики A.

<details open>
<summary>Kotlin</summary>

```kotlin
import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetSnapshotJson

fun main() {
    val a = OrSet<String>("A")
    val b = OrSet<String>("B")
    val json = OrSetSnapshotJson.forStrings()

    a.add("I42")
    b.merge(json.decode(json.encode(a.snapshot())))
    println(b.read()) // [I42]
}
```

</details>

<details>
<summary>Java</summary>

```java
import io.github.radonious.replicanto.OrSet;
import io.github.radonious.replicanto.OrSetSnapshotJson;

class Example {
    public static void main(String[] args) {
        var a = new OrSet<String>("A");
        var b = new OrSet<String>("B");
        var json = OrSetSnapshotJson.forStrings();

        a.add("I42");
        b.merge(json.decode(json.encode(a.snapshot())));
        System.out.println(b.read()); // [I42]
    }
}
```

</details>

## Возможности

| Тип | Что реплицирует |
| --- | --- |
| OR-Set | Множество с добавлением и удалением. Поддерживает полные снимки и дельты. |
| G-Set | Множество, которое растёт за счёт добавлений. |
| G-Counter | Счётчик с приращениями. |
| PN-Counter | Счётчик с приращениями и уменьшениями. |
| LWW-Register | Одно значение с выбором победителя по логической версии. |
| ReplicatedText | Текст с конкурентными вставками и удалениями. |

Полные снимки доступны для всех шести типов. [Типы CRDT и правила слияния](https://radonious.github.io/replicanto/replication/crdt-types/)

## Примеры

| Пример | Что можно проверить |
| --- | --- |
| [Java и Kotlin](examples/quickstart/) | Подключение пакета и обмен снимками. |
| [Hibernate и Spring Boot](examples/replicanto-spring-boot/) | [Модуль Hibernate](replicanto-hibernate/) автоматически сохраняет аннотированные поля OR-Set при обычных операциях `Set`. Явные команды доступны для всех шести CRDT. |
| [Стенд PostgreSQL](examples/replicanto-postgres/) | Репликация OR-Set на двух или четырёх узлах, разрыв связи, перезапуск, подтверждения и полный снимок при потере базы дельты. |
| [Офлайн-заметка](examples/offline-note/) | Локальные правки в Desktop, Android и iPhone-клиентах и обмен через один сервер PostgreSQL. |

## Разработка

Для сборки из исходников задайте `JAVA_HOME` на JDK из [`.java-version`](.java-version) и запустите Gradle Wrapper.

```sh
sh ./gradlew build checkKotlinAbi
sh ./gradlew -p examples/quickstart test
```

В Windows вместо `sh ./gradlew` используйте `.\gradlew.bat`. Эталон JVM-сигнатур хранится в [`gradle/abi/replicanto.api`](gradle/abi/replicanto.api). [Локальная сборка сайта и выпуск пакетов](docs/guides/contributing/documentation.md)

Лицензия MIT. [Текст лицензии](LICENSE)
