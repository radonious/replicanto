# Replicanto

[RU](README.md) · **EN**

Replicanto is a library for Java and Kotlin that merges independent changes using CRDTs. Applications store and exchange snapshots, while the library merges sets, counters, registers, and text according to the rules of the selected type.

[Quick start](https://radonious.github.io/replicanto/getting-started/) · [Use cases](https://radonious.github.io/replicanto/cases/) · [API reference](https://radonious.github.io/replicanto/api/)

[![JVM CI](https://github.com/radonious/replicanto/actions/workflows/jvm-tests.yml/badge.svg?branch=main)](https://github.com/radonious/replicanto/actions/workflows/jvm-tests.yml)
[![Version 0.1.0](https://img.shields.io/badge/version-0.1.0-2867B2)](https://github.com/radonious/replicanto/tree/v0.1.0)
[![JDK 25](https://img.shields.io/badge/JDK-25%2B-5C4EE5)](https://radonious.github.io/replicanto/getting-started/)
[![MIT License](https://img.shields.io/badge/license-MIT-288348)](LICENSE)

## Usage

<details>
<summary>replicanto — CRDT core</summary>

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

[Java and Kotlin examples](examples/quickstart/)

</details>

<details>
<summary>replicanto-sync — exchange between replicas</summary>

The application provides storage for both replicas. In this example, messages are delivered directly through `receive`.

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

[Transport and storage configuration](docs/guides/replication/peer-sync.md)

</details>

<details>
<summary>replicanto-hibernate — PostgreSQL persistence</summary>

This example uses a configured `EntityManagerFactory` and PostgreSQL with the Replicanto migrations applied.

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

[Hibernate and PostgreSQL integration](docs/guides/integrations/hibernate.md)

</details>

## Installation

Installation requires JDK 25 or later, a GitHub username in `GITHUB_ACTOR`, and a classic personal access token with the `read:packages` scope in `GITHUB_TOKEN`. The quick start covers setup and building from source. [Quick start](https://radonious.github.io/replicanto/getting-started/)

Add the repository and dependency to your application’s `build.gradle.kts`.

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

## Features

| Type | What it replicates |
| --- | --- |
| OR-Set | A set with additions and removals. |
| G-Set | A grow-only set. |
| G-Counter | A grow-only counter. |
| PN-Counter | A counter with increments and decrements. |
| LWW-Register | A single value resolved by logical version. |
| ReplicatedText | Text with concurrent insertions and deletions. |

Full snapshots and deltas are available for all six types in the current development version. [CRDT types and merge rules](https://radonious.github.io/replicanto/replication/crdt-types/)

## Architecture

```mermaid
flowchart TD
    A["Application"] --> H["replicanto-hibernate"]
    H --> S["replicanto-sync"]
    S --> C["replicanto"]
    H --> DB["PostgreSQL"]
    S <-->|HTTP| R["Another replica"]
```

### Replica synchronization

```mermaid
sequenceDiagram
    participant A as Replica A
    participant B as Replica B

    opt Initial synchronization
        A->>B: Full snapshot
        B->>B: Merge and persist
        B-->>A: Acknowledgment
    end

    opt Regular exchange
        A->>A: Local update
        A->>B: Delta from acknowledged snapshot
        B->>B: Merge and persist
        B-->>A: Acknowledgment
    end

    opt Exchange recovery
        A->>B: Delta
        B-->>A: Full snapshot required
        A->>B: Full snapshot
        B->>B: Merge and persist
        B-->>A: Acknowledgment
    end
```

## Examples

| Example | What it demonstrates |
| --- | --- |
| [Java and Kotlin](examples/quickstart/) | Package setup and snapshot exchange. |
| [Hibernate and Spring Boot](examples/replicanto-spring-boot/) | The Hibernate module automatically persists annotated OR-Set fields during standard `Set` operations. Explicit commands are available for all six CRDT types. |
| [PostgreSQL testbed](examples/replicanto-postgres/) | OR-Set replication across two or four nodes, network partitions, restarts, acknowledgments, and full snapshot recovery. |

MIT License. [License text](LICENSE)
