# Типы CRDT

| Тип | Когда выбрать | Локальные операции | Слияние полного снимка | Содержимое дельты |
| --- | --- | --- | --- | --- |
| [`OrSet<E>`](or-set.md) | Метки и списки участников с удалением | `add`, `remove`, `read` | Объединяет добавления и метки удаления. Конкурентное добавление сохраняется, если удаление его ещё не наблюдало | Новые добавления и метки удаления |
| `GSet<E>` | Множество, которое только растёт | `add`, `read` | Объединяет элементы | Новые элементы |
| `GCounter` | Просмотры и другие накопительные счётчики | `increment`, `read` | Берёт максимальный счётчик каждой реплики | Накопленные значения выросших компонент |
| `PnCounter` | Счётчик с прибавлением и вычитанием | `increment`, `decrement`, `read` | Берёт отдельный максимум для положительных и отрицательных компонент. Результат равен их разности | Накопленные значения выросших компонент прибавлений и вычитаний |
| `LwwRegister<E>` | Одно значение с детерминированным выбором между конкурентными записями | `write`, `read` | Выбирает максимальную пару из логического счётчика и идентификатора реплики | Победившая запись, если она изменилась |
| `ReplicatedText` | Совместный текст со вставкой и удалением | `insert`, `remove`, `replace`, `read` | Объединяет вставки и метки удаления | Новые вставки и метки удаления |

Для передачи вызовите `snapshot()`, сериализуйте результат и передайте принимающей реплике. На ней декодируйте снимок и вызовите `merge(snapshot)`. Повторная доставка полного снимка идемпотентна. Вызывайте методы одного экземпляра последовательно. Каждому независимому автору назначьте собственный устойчивый идентификатор и после перезапуска восстановите сохранённый снимок до следующей правки.

Для инкрементального обмена вызовите `deltaSince(base)`, где `base` — полный снимок отправителя, чьё состояние уже подтвердил получатель. База должна входить в текущее состояние отправителя. Принимающая сторона декодирует дельту и вызывает `mergeDelta(delta)`. При наличии базы слияние дельты даёт то же состояние, что и слияние полного снимка. Повторно доставленная дельта идемпотентна.

Приложение хранит подтверждённую базу отдельно для каждого получателя. Если её нет, отправьте полный снимок. `mergeDelta` возвращает `true` при успешном слиянии, в том числе при повторной доставке. OR-Set возвращает `false`, если отсутствует удаляемое добавление. ReplicatedText возвращает `false`, если отсутствует опора для вставки или удаляемая позиция. В обоих случаях состояние сохраняется, а получатель может восстановиться из полного снимка. [Гарантии обмена OR-Set](or-set.md)

| Тип | Кодек снимка | Кодек дельты |
| --- | --- | --- |
| `OrSet<String>` | `OrSetSnapshotJson.forStrings()` | `CrdtSnapshotJson.orSetDeltaForStrings()` |
| `GSet<String>` | `CrdtSnapshotJson.gSetForStrings()` | `CrdtSnapshotJson.gSetDeltaForStrings()` |
| `GCounter` | `CrdtSnapshotJson.gCounter()` | `CrdtSnapshotJson.gCounterDelta()` |
| `PnCounter` | `CrdtSnapshotJson.pnCounter()` | `CrdtSnapshotJson.pnCounterDelta()` |
| `LwwRegister<String>` | `CrdtSnapshotJson.lwwRegisterForStrings()` | `CrdtSnapshotJson.lwwRegisterDeltaForStrings()` |
| `ReplicatedText` | `CrdtSnapshotJson.text()` | `CrdtSnapshotJson.textDelta()` |

Для обобщённых типов используйте `OrSetSnapshotJson(serializer)` и фабрики `orSetDelta(serializer)`, `gSet(serializer)`, `gSetDelta(serializer)`, `lwwRegister(serializer)` и `lwwRegisterDelta(serializer)` у `CrdtSnapshotJson`. JSON в `CrdtSnapshotJson` содержит поля `format`, `version` и `state`. Снимки и дельты имеют собственные идентификаторы формата. Полный снимок OR-Set сохраняет схему `OrSetSnapshotJson` версии 1.

```kotlin
val first = GCounter("A")
val second = GCounter("B")
val snapshotJson = CrdtSnapshotJson.gCounter()
val deltaJson = CrdtSnapshotJson.gCounterDelta()

first.increment(2)
val base = first.snapshot()
second.merge(snapshotJson.decode(snapshotJson.encode(base)))
second.increment(3)
first.increment(4)
val delta = deltaJson.encode(first.deltaSince(base))
check(second.mergeDelta(deltaJson.decode(delta)))
check(second.read() == 9L)
```

Счётчики принимают неотрицательные величины операций. При выходе за диапазон `Long` операция завершается ошибкой. Регистр повышает логический счётчик относительно всех известных записей. При конкурентных записях с одинаковым счётчиком побеждает больший идентификатор реплики в порядке Kotlin `String`. До первой записи `read()` возвращает `null`.

## ReplicatedText

Позиции считаются в кодовых точках Unicode с нуля. Индекс вставки может совпадать с длиной текста. `remove(from, until)` удаляет полуоткрытый диапазон. Слияние сохраняет вставки рядом с уже удалённым символом и выбирает единый порядок конкурентных вставок. Снимки хранят удалённые символы как опорные позиции для последующих вставок.

`replace(from, until, text)` заменяет диапазон за один вызов. Перед изменением ядро проверяет границы, корректность Unicode и наличие свободных идентификаторов. Вставка получает новые идентификаторы и привязывается к символу перед исходным диапазоном. Конкурентные вставки сохраняются. У вставок с общей опорой сначала идёт вставка с большим логическим номером, а при равенстве — с лексикографически большим ID реплики. За каждой вставкой следует её поддерево. Например, если A заменит эмодзи на X в тексте «а🌍б», а B вставит Y перед эмодзи с тем же логическим номером, обе реплики получат «аYXб».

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
