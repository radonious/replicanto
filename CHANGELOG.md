# История изменений

## 0.1.1 — в разработке

- Добавлена проверка одной офлайн-заметки через Desktop, Android Emulator и iPhone Simulator с общим PostgreSQL. [PR #18](https://github.com/radonious/replicanto/pull/18)
- Добавлен воспроизводимый бенчмарк полного и дельта-обмена OR-Set на четырёх репликах. Результаты каждого прогона сохраняются в CSV. [PR #27](https://github.com/radonious/replicanto/pull/27)
- Сходимость всех шести CRDT проверяется при перестановке, повторной доставке и восстановлении из снимка. Отдельные тесты читают снимки версии `0.1.0` и продолжают запись. [PR #29](https://github.com/radonious/replicanto/pull/29) · [PR #31](https://github.com/radonious/replicanto/pull/31)
- Java-потребитель проверяет обмен текстом и дельтами OR-Set, а также кодек для Java `record`. [PR #33](https://github.com/radonious/replicanto/pull/33)
- Уточнены инструкции по запуску примеров, выбору CRDT и подключению Hibernate в стороннем приложении. [PR #36](https://github.com/radonious/replicanto/pull/36) · [PR #38](https://github.com/radonious/replicanto/pull/38)

При обновлении с `0.1.0` сохраните прежние идентификаторы реплик и снимки. JVM API и форматы снимков совместимы с предыдущей версией. Для обновления ядра достаточно изменить версию зависимости после публикации. Примеры Hibernate используют миграции из исходного архива.

## 0.1.0

Первый фиксированный JVM-пакет для JDK 25. Включает OR-Set, G-Set, G-Counter, PN-Counter, LWW-Register и ReplicatedText, JSON-кодеки снимков и дельты OR-Set. [Релиз v0.1.0](https://github.com/radonious/replicanto/releases/tag/v0.1.0)
