# Офлайн-заметка Replicanto

Одна заметка редактируется локально и обменивается полным снимком через `PUT /note`. Сервер сливает изменения с JSONB-состоянием в PostgreSQL под блокировкой строки и возвращает снимок после commit. Каждый клиент хранит свой ID и состояние в отдельном каталоге. При повторном обмене уже принятый снимок можно передать снова.

В опыте используется одна заметка и локальный HTTP-сервер. Позиции вставки и границы удаления вводятся в кодовых точках Unicode, начиная с нуля.

## PostgreSQL и сервер

Из корня репозитория запустите PostgreSQL через Docker Compose, затем сервер с JDK из `.java-version`:

```sh
docker compose -f examples/replicanto-postgres/compose.yaml up -d --wait
sh ./gradlew -p examples/offline-note runNoteServer
```

Эндпоинт по умолчанию — `http://127.0.0.1:8080/note`. Чтобы сменить порт, передайте `--args='8081'`. Для своей БД задайте `REPLICANTO_NOTE_JDBC_URL`, `REPLICANTO_NOTE_DB_USER` и `REPLICANTO_NOTE_DB_PASSWORD`. При первом запуске сервер создаёт таблицу `replicanto_editor_note`.

## Desktop

В отдельном терминале откройте локальную заметку:

```sh
sh ./gradlew --no-daemon -q -p examples/offline-note runDesktopNote --args='/tmp/replicanto-desktop'
```

Введите `insert 0 Привет`, `read`, `sync http://127.0.0.1:8080/note` или `quit`. Для удаления используйте `remove <начало> <конец>`, для замены — `replace <начало> <конец> <текст>`. Конец не входит в диапазон. Замена сохраняет новый снимок одной записью. При следующем запуске с тем же каталогом клиент восстанавливает ID и правки.

### Замена диапазона при офлайн-работе

Запустите сервер с пустой заметкой и откройте два Desktop-клиента с разными новыми каталогами. Используйте адрес `http://127.0.0.1:8080/note` для команд `sync`.

| Шаг | Клиент A | Клиент B |
| --- | --- | --- |
| Подготовка | Выполните `insert 0 Купить 🔑`, затем `sync` с адресом сервера. | Выполните `sync` после A. В обеих копиях появится «Купить 🔑». |
| Правки без обмена | Выполните `replace 7 8 билеты на поезд`. Эмодзи занимает одну позицию. | Выполните `insert 8 , взять паспорт`. |
| Возобновление обмена | Выйдите через `quit`, откройте тот же каталог и выполните `read`. Замена сохранилась. Выполните `sync`. | После A выполните `sync`, затем повторите `sync` на A. |

Обе копии покажут `Купить билеты на поезд, взять паспорт`.

### Автоматическая проверка демонстрации

Для проверки с чистого запуска используйте отдельный экземпляр PostgreSQL.
Из корня репозитория запустите его и сервер заметки:

```sh
docker compose -p replicanto-note-demo -f examples/replicanto-postgres/compose.yaml up -d --wait
sh ./gradlew -p examples/offline-note runNoteServer --max-workers=2
```

В другом терминале выполните:

```sh
sh ./gradlew -p examples/offline-note verifyOfflineNote --max-workers=2
```

Сценарий требует пустую заметку на сервере. Он создаёт два временных локальных каталога,
проверяет независимые правки и повторное открытие сохранённой заметки, затем сравнивает
видимый текст и полные снимки после обмена.
По завершении остановите сервер и удалите только выделенный для этой демонстрации
контейнер и его том:

```sh
docker compose -p replicanto-note-demo -f examples/replicanto-postgres/compose.yaml down -v
```

## Android

Установите Android SDK 36, задайте `ANDROID_HOME` и запустите эмулятор с Android 13 или новее. Из корня репозитория выполните:

```sh
sh ./gradlew -p examples/offline-note/android installDebug
adb shell am start -n io.github.radonious.replicanto.editor.android/.NoteActivity
```

Android Emulator обращается к серверу на хосте по адресу `http://10.0.2.2:8080/note`. Кнопки вставки и удаления сохраняют правки сразу. Кнопка синхронизации отправляет их при доступном сервере.

## iPhone Simulator

На Apple Silicon с Xcode и установленным iOS Simulator запустите:

```sh
sh examples/offline-note/ios/build-simulator.sh
xcrun simctl install booted examples/offline-note/build/ios/ReplicantoNote.app
xcrun simctl launch booted io.github.radonious.replicanto.note
```

Симулятор обращается к серверу через `http://127.0.0.1:8080/note`. Сборка для симулятора использует тот же Kotlin-код, что и JVM. Для проверки общей логики из корня выполните `sh ./gradlew -p examples/offline-note jvmTest`.

## Сценарий проверки

В GitHub Actions откройте workflow [iOS note example](https://github.com/radonious/replicanto/actions/workflows/ios-example.yml) и включите параметр `require_android` при ручном запуске. Desktop, Android Emulator и iPhone Simulator используют один PostgreSQL. После независимых правок, перезапуска клиента и удаления символа все три клиента должны показать `AI`. Для проверки пары Desktop и iPhone используйте параметр по умолчанию.

Для прогона с Android CI использует готовые бинарники PostgreSQL 17 из Postgres.app с проверкой SHA-256. При локальном запуске скрипта проверки можно указать каталог с `initdb`, `pg_ctl` и `psql` в `REPLICANTO_POSTGRES_BIN`. При пустом значении скрипт использует Homebrew.

На пустом сервере синхронизируйте все клиенты. На одном вставьте `A` с позиции 0 и оставьте правку локально. На другом вставьте `B` с позиции 0 и синхронизируйте его с сервером. Перезапустите первый клиент, убедитесь, что сохранилась строка `A`, затем выполните обмен на каждом клиенте. Во всех копиях окажутся оба символа в одном порядке. Порядок задаётся ID реплик. Повторите синхронизацию, затем удалите один символ и выполните обмен снова.
