# Replicanto

Replicanto — библиотека для Java и Kotlin, которая объединяет независимые изменения с помощью CRDT. Приложение хранит и передаёт снимки, а библиотека сливает множества, счётчики, регистр и текст по правилам выбранного типа.

[Быстрый старт](https://radonious.github.io/replicanto/getting-started/) · [Практические кейсы](https://radonious.github.io/replicanto/cases/) · [Справочник API](https://radonious.github.io/replicanto/api/)

[![JVM CI](https://github.com/radonious/replicanto/actions/workflows/jvm-tests.yml/badge.svg?branch=main)](https://github.com/radonious/replicanto/actions/workflows/jvm-tests.yml)
[![Версия 0.1.0](https://img.shields.io/badge/version-0.1.0-2867B2)](https://github.com/radonious/replicanto/tree/v0.1.0)
[![JDK 25](https://img.shields.io/badge/JDK-25%2B-5C4EE5)](https://radonious.github.io/replicanto/getting-started/)
[![Лицензия MIT](https://img.shields.io/badge/license-MIT-288348)](LICENSE)

## Пример использования

<details open>
<summary>replicanto — ядро CRDT</summary>

```kotlin
import io.github.radonious.replicanto.OrSet

fun main() {
    val a = OrSet<String>("A")
    val b = OrSet<String>("B")

    a.add("x")
    b.add("y")

    a.merge(b.snapshot())
    b.merge(a.snapshot())

    check(a.read() == setOf("x", "y"))
    check(b.read() == a.read())
}
```

[Примеры на Java и Kotlin](examples/quickstart/)

</details>

<details>
<summary>replicanto-sync — обмен между репликами</summary>

Приложение передаёт хранилища двух реплик. В примере сообщения доставляются напрямую через `receive`.

```kotlin
import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetSnapshotJson
import io.github.radonious.replicanto.sync.*
import kotlinx.serialization.builtins.serializer

fun synchronize(storeA: SyncStore, storeB: SyncStore) {
    val json = OrSetSnapshotJson.forStrings()
    val codecs = mapOf("set" to CrdtSyncCodecs.orSet(String.serializer()))
    val id = SyncObjectId("set", "example")
    val a = PeerSync("A", storeA, codecs)
    val b = PeerSync("B", storeB, codecs)

    a.updateLocal(id) { previous ->
        val set = OrSet<String>("A")
        previous?.let { set.merge(json.decode(it.decodeToString())) }
        set.add("x")
        json.encode(set.snapshot()).encodeToByteArray()
    }

    a.exchange("B", id, SyncTransport { b.receive(it) })

    val state = OrSet<String>("B")
    state.merge(json.decode(requireNotNull(b.readLocal(id)).decodeToString()))
    check("x" in state.read())
}
```

[Настройка транспорта и хранилища](docs/guides/replication/peer-sync.md)

</details>

<details>
<summary>replicanto-hibernate — хранение в PostgreSQL</summary>

Пример использует настроенную `EntityManagerFactory` и PostgreSQL с применёнными миграциями Replicanto.

```kotlin
import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetSnapshotJson
import io.github.radonious.replicanto.postgres.HibernatePeerSyncStore
import io.github.radonious.replicanto.sync.*
import jakarta.persistence.EntityManagerFactory
import kotlinx.serialization.builtins.serializer

fun persist(factory: EntityManagerFactory) {
    val json = OrSetSnapshotJson.forStrings()
    val codecs = mapOf("set" to CrdtSyncCodecs.orSet(String.serializer()))
    val id = SyncObjectId("set", "example")
    val sync = PeerSync("A", HibernatePeerSyncStore(factory), codecs)

    sync.updateLocal(id) { previous ->
        val set = OrSet<String>("A")
        previous?.let { set.merge(json.decode(it.decodeToString())) }
        set.add("x")
        json.encode(set.snapshot()).encodeToByteArray()
    }

    val restored = PeerSync("A", HibernatePeerSyncStore(factory), codecs)
    val state = OrSet<String>("A")
    state.merge(json.decode(requireNotNull(restored.readLocal(id)).decodeToString()))
    check("x" in state.read())
}
```

[Интеграция с Hibernate и PostgreSQL](docs/guides/integrations/hibernate.md)

</details>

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
| OR-Set | Множество с добавлением и удалением. |
| G-Set | Множество, которое растёт за счёт добавлений. |
| G-Counter | Счётчик с приращениями. |
| PN-Counter | Счётчик с приращениями и уменьшениями. |
| LWW-Register | Одно значение с выбором победителя по логической версии. |
| ReplicatedText | Текст с конкурентными вставками и удалениями. |

Полные снимки и дельты доступны для всех шести типов в текущей версии разработки. [Типы CRDT и правила слияния](https://radonious.github.io/replicanto/replication/crdt-types/)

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

    opt Первая синхронизация
        A->>B: Полный снимок
        B->>B: Слияние и сохранение
        B-->>A: Подтверждение
    end

    opt Обычный обмен
        A->>A: Локальное изменение
        A->>B: Дельта от подтверждённого снимка
        B->>B: Слияние и сохранение
        B-->>A: Подтверждение
    end

    opt Восстановление обмена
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

## Разработка

Для сборки из исходников задайте `JAVA_HOME` на JDK из [`.java-version`](.java-version) и запустите Gradle Wrapper.

```sh
sh ./gradlew build checkKotlinAbi
sh ./gradlew -p examples/quickstart test
```

В Windows вместо `sh ./gradlew` используйте `.\gradlew.bat`. Эталон JVM-сигнатур хранится в [`gradle/abi/replicanto.api`](gradle/abi/replicanto.api). [Локальная сборка сайта и выпуск пакетов](docs/guides/contributing/documentation.md)

Лицензия MIT. [Текст лицензии](LICENSE)
