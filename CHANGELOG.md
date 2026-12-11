# История изменений

## 0.1.1 — в разработке

- Добавлена проверка одной офлайн-заметки через Desktop, Android Emulator и iPhone Simulator с общим PostgreSQL. [PR #18](https://github.com/radonious/replicanto/pull/18)
- Добавлен воспроизводимый бенчмарк полного и дельта-обмена OR-Set на четырёх репликах. Результаты каждого прогона сохраняются в CSV. [PR #27](https://github.com/radonious/replicanto/pull/27)
- Сходимость всех шести CRDT проверяется при перестановке, повторной доставке и восстановлении из снимка. Отдельные тесты читают снимки версии `0.1.0` и продолжают запись. [PR #29](https://github.com/radonious/replicanto/pull/29) · [PR #31](https://github.com/radonious/replicanto/pull/31)
- Java-потребитель проверяет обмен текстом и дельтами OR-Set, а также кодек для Java `record`. [PR #33](https://github.com/radonious/replicanto/pull/33)
- Уточнены инструкции по запуску примеров, выбору CRDT и подключению Hibernate в стороннем приложении. [PR #36](https://github.com/radonious/replicanto/pull/36) · [PR #38](https://github.com/radonious/replicanto/pull/38)
- Существующие строки PostgreSQL можно подключить к OR-Set с сохранением их текущих меток. [PR #55](https://github.com/radonious/replicanto/pull/55)
- `ReplicatedText.replace` заменяет диапазон текста одной операцией. Офлайн-сессия сохраняет результат одной записью. [PR #56](https://github.com/radonious/replicanto/pull/56)
- CI публикует `replicanto-hibernate` вместе с ядром. Независимый Spring Boot-проект проверяет опубликованный адаптер на PostgreSQL. [PR #57](https://github.com/radonious/replicanto/pull/57)
- Описано и проверено восстановление пишущей реплики OR-Set с новым ID после потери БД. [PR #59](https://github.com/radonious/replicanto/pull/59)
- При поэтапном обновлении Hibernate-реплики могут обмениваться снимками согласованного набора полей, сохраняя значения остальных полей. [PR #60](https://github.com/radonious/replicanto/pull/60)
- Пакетное редактирование OR-Set принимает один `operationId`. Сохранение формы применяет разницу с исходным снимком и сохраняет конкурентное повторное добавление метки. [PR #61](https://github.com/radonious/replicanto/pull/61) · [PR #62](https://github.com/radonious/replicanto/pull/62)

При обновлении ядра с `0.1.0` сохраните прежние идентификаторы реплик и снимки. Проверки JVM ABI и чтения снимков покрывают переход с `0.1.0`. Для первого подключения адаптера используйте пакет и ядро одной версии. Служебные миграции и порядок обмена при изменении состава полей описаны в руководстве по Hibernate. [Руководство](https://radonious.github.io/replicanto/integrations/hibernate/)

## 0.1.0

Первый фиксированный JVM-пакет для JDK 25. Включает OR-Set, G-Set, G-Counter, PN-Counter, LWW-Register и ReplicatedText, JSON-кодеки снимков и дельты OR-Set. [Исходники v0.1.0](https://github.com/radonious/replicanto/tree/v0.1.0) · [Установка пакета](https://radonious.github.io/replicanto/getting-started/)
