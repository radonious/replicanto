# Типы CRDT

| Тип | Локальные операции | Правило слияния полного снимка |
| --- | --- | --- |
| `GSet<E>` | `add`, `read` | Объединение элементов |
| `GCounter` | `increment`, `read` | Максимум счётчика для каждой реплики |
| `PnCounter` | `increment`, `decrement`, `read` | Отдельный максимум для положительных и отрицательных компонент. Результат равен их разности |
| `LwwRegister<E>` | `write`, `read` | Максимальная пара из логического счётчика и идентификатора реплики |
| `ReplicatedText` | `insert`, `remove`, `read` | Объединение вставок и меток удаления |
| [`OrSet<E>`](or-set.md) | `add`, `remove`, `read` | Объединение добавлений и меток удаления |

Для передачи вызовите `snapshot()`, сериализуйте результат и передайте принимающей реплике. На ней декодируйте снимок и вызовите `merge(snapshot)`. Повторная доставка полного снимка идемпотентна. Вызывайте методы одного экземпляра последовательно. Каждому независимому автору назначьте собственный устойчивый идентификатор и после перезапуска восстановите сохранённый снимок до следующей правки.

`CrdtSnapshotJson` предоставляет фабрики `gSetForStrings()`, `gCounter()`, `pnCounter()`, `lwwRegisterForStrings()` и `text()`. Для других типов элементов передайте `KSerializer` в `gSet(serializer)` или `lwwRegister(serializer)`. Формат содержит поля `format`, `version` и `state`. Полные снимки OR-Set версии 1 передаются через `OrSetSnapshotJson`.

```kotlin
val first = GCounter("A")
val second = GCounter("B")
val json = CrdtSnapshotJson.gCounter()

first.increment(2)
second.increment(3)
second.merge(json.decode(json.encode(first.snapshot())))
check(second.read() == 5L)
```

Счётчики принимают неотрицательные величины операций. При выходе за диапазон `Long` операция завершается ошибкой. Регистр повышает логический счётчик относительно всех известных записей. При конкурентных записях с одинаковым счётчиком побеждает больший идентификатор реплики в порядке Kotlin `String`. До первой записи `read()` возвращает `null`.

## ReplicatedText

Позиции считаются в кодовых точках Unicode с нуля. Индекс вставки может совпадать с длиной текста. `remove(from, until)` удаляет полуоткрытый диапазон. Слияние сохраняет вставки рядом с уже удалённым символом и выбирает единый порядок конкурентных вставок. Снимки хранят удалённые символы как опорные позиции для последующих вставок.

```kotlin
val first = ReplicatedText("A")
val second = ReplicatedText("B")
val json = CrdtSnapshotJson.text()

first.insert(0, "Привет")
second.merge(json.decode(json.encode(first.snapshot())))
second.insert(6, "!")
first.merge(second.snapshot())
check(first.read() == "Привет!")
```

В каталоге [`examples/offline-note`](https://github.com/radonious/replicanto/tree/main/examples/offline-note) находится пример одной офлайн-заметки. Клиент хранит собственный идентификатор и снимок, а при подключении обменивается полным состоянием с сервером на PostgreSQL.
