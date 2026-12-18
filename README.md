# Replicanto

Replicanto — библиотека для Java и Kotlin, которая объединяет независимые изменения с помощью CRDT. Приложение хранит и передаёт снимки, а библиотека сливает множества, счётчики, регистр и текст по правилам выбранного типа.

[Быстрый старт](https://radonious.github.io/replicanto/getting-started/) · [Демо офлайн-заметки](#демо-офлайн-заметки) · [Практические кейсы](https://radonious.github.io/replicanto/cases/) · [Справочник API](https://radonious.github.io/replicanto/api/)

[![JVM CI](https://github.com/radonious/replicanto/actions/workflows/jvm-tests.yml/badge.svg?branch=main)](https://github.com/radonious/replicanto/actions/workflows/jvm-tests.yml)
[![Версия 0.1.0](https://img.shields.io/badge/version-0.1.0-2867B2)](https://github.com/radonious/replicanto/tree/v0.1.0)
[![JDK 25](https://img.shields.io/badge/JDK-25%2B-5C4EE5)](https://radonious.github.io/replicanto/getting-started/)
[![Лицензия MIT](https://img.shields.io/badge/license-MIT-288348)](LICENSE)

## Демо офлайн-заметки

![Две копии заметки расходятся при офлайн-правках и получают общий текст после обмена](docs/guides/assets/offline-note-demo.gif)

На одной реплике эмодзи заменяют текстом, на другой дописывают конец заметки. После обмена обе копии содержат «Купить билеты на поезд, взять паспорт». [Команды для двух Desktop-клиентов](examples/offline-note/#замена-диапазона-при-офлайн-работе)

## Пример "Список покупок"

Простая ситуация: Лена купила молоко и вычеркнула его из общего списка покупок без интернета. Из-за этого о ее изменении пока что знает только она. Пока интернета нет и ее правки не были отправлены, Саша добавил туда яблоки. Через какое-то время, после обмена правками, в обоих списках остаются только яблоки.

Реплики клиентов сначала получают один список. Затем каждая меняет свою копию. При восстановлении связи приложение обменивается JSON-снимками, и обе реплики получают `[apples]` тем самым синхронизируясь.

<details open>
<summary>Kotlin</summary>

```kotlin
import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetSnapshotJson

fun main() {
    val a = OrSet<String>("A")
    val b = OrSet<String>("B")
    val json = OrSetSnapshotJson.forStrings()

    a.add("milk")
    b.merge(json.decode(json.encode(a.snapshot())))

    a.remove("milk")
    b.add("apples")

    val fromA = json.encode(a.snapshot())
    val fromB = json.encode(b.snapshot())
    a.merge(json.decode(fromB))
    b.merge(json.decode(fromA))

    check(a.read() == setOf("apples"))
    check(b.read() == a.read())
    println(a.read()) // [apples]
}
```

</details>

<details>
<summary>Java</summary>

```java
import io.github.radonious.replicanto.OrSet;
import io.github.radonious.replicanto.OrSetSnapshotJson;
import java.util.Set;

public class QuickStartJava {
    public static void main(String[] args) {
        var a = new OrSet<String>("A");
        var b = new OrSet<String>("B");
        var json = OrSetSnapshotJson.forStrings();

        a.add("milk");
        b.merge(json.decode(json.encode(a.snapshot())));

        a.remove("milk");
        b.add("apples");

        String fromA = json.encode(a.snapshot());
        String fromB = json.encode(b.snapshot());
        a.merge(json.decode(fromB));
        b.merge(json.decode(fromA));

        if (!a.read().equals(Set.of("apples")) || !b.read().equals(a.read())) {
            throw new IllegalStateException("В обоих списках должны остаться только яблоки.");
        }
        System.out.println(a.read()); // [apples]
    }
}
```

</details>

[Запустить оба примера](examples/quickstart/) · [Проверить список покупок на двух узлах](https://radonious.github.io/replicanto/cases/shopping-list/)

## Подключение

Для подключения нужны JDK 25 или новее, логин GitHub в `GITHUB_ACTOR` и классический токен с правом `read:packages` в `GITHUB_TOKEN`. Полная настройка и подключение из исходников описаны в быстром старте. [Быстрый старт](https://radonious.github.io/replicanto/getting-started/)

Добавьте в `build.gradle.kts` приложения:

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

## Архитектура

```mermaid
flowchart TD
    A["Приложение"] --> H["replicanto-hibernate"]
    H --> S["replicanto-sync"]
    S --> C["replicanto"]
    H --> DB["PostgreSQL"]
    S <-->|HTTP| R["Другая реплика"]
```

### Синхронизация реплик

```mermaid
sequenceDiagram
    participant A as Реплика A
    participant B as Реплика B

    rect rgb(225, 238, 250)
        Note over A,B: Первая синхронизация
        A->>B: Полный снимок
        B->>B: Слияние и сохранение
        B-->>A: Подтверждение
    end

    rect rgb(225, 245, 230)
        Note over A,B: Обычный обмен
        A->>A: Локальное изменение
        A->>B: Дельта от подтверждённого снимка
        B->>B: Слияние и сохранение
        B-->>A: Подтверждение
    end

    rect rgb(250, 235, 220)
        Note over A,B: Восстановление обмена
        A->>B: Дельта
        B-->>A: Требуется полный снимок
        A->>B: Полный снимок
        B->>B: Слияние и сохранение
        B-->>A: Подтверждение
    end
```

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
