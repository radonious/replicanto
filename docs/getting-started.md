# Быстрый старт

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

```kotlin
import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetSnapshotJson

fun main() {
    val a = OrSet<String>("A")
    val b = OrSet<String>("B")
    val json = OrSetSnapshotJson.forStrings()

    a.add("I42")
    val first = json.encode(a.snapshot())
    b.merge(json.decode(first))

    a.remove("I42")
    b.add("I42")
    a.merge(json.decode(json.encode(b.snapshot())))
    b.merge(json.decode(json.encode(a.snapshot())))
    check(a.read() == setOf("I42"))
    check(b.read() == a.read())

    a.remove("I42")
    b.merge(json.decode(json.encode(a.snapshot())))
    b.merge(json.decode(first))
    check(a.read().isEmpty() && b.read().isEmpty())
}
```

В Java используются те же методы и фабрика `OrSetSnapshotJson.forStrings()`. Рабочие примеры и проверки публичного API доступны в [README](https://github.com/radonious/replicanto#java) и [проекте consumer](https://github.com/radonious/replicanto/tree/main/consumer).
