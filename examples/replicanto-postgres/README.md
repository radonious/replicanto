# Replicanto с Hibernate и PostgreSQL

JVM-сервис обслуживает команды `Team` с полем `active_incidents` и подключает Replicanto через `includeBuild("../replicanto")`. Каждому HTTP-запросу соответствует отдельный `EntityManager`. Для локальной команды адаптер сначала блокирует `operationId` в журнале, затем строку команды. Входящее слияние блокирует ту же строку. Commit сохраняет видимое поле, полный OR-Set и запись о локальной команде. Входящие снимки записывают команду и состояние поля. HTTP-подтверждение выдаётся после локального commit.

Если две первые доставки одновременно создают один UUID, PostgreSQL разрешает только одну вставку. Сервис повторяет команду создания или приём снимка в новом `EntityManager`, всего до трёх попыток. Повтор относится к `23505` на ключе `team_pkey`; другие ошибки PostgreSQL обрабатываются как ошибки операции. Сервис использует изоляцию `READ COMMITTED`. Для прямых вызовов из библиотек приложения транзакцию открывает вызывающий код. [Тест вызова из Java](src/test/java/io/github/radonious/replicanto/postgres/JavaIncidentAdapterProbe.java)

## Подготовка рабочей папки

Разместите рядом `replicanto/`, `replicanto-in-memory/` и `replicanto-postgres/` из одной версии рабочей папки. Например, из новой пустой папки перенесите исходники и Wrapper из имеющейся копии.

```sh
source_dir=/path/to/MD
(
  cd "$source_dir"
  tar --exclude=.git --exclude=.gradle --exclude=.kotlin --exclude=build \
      -cf - replicanto replicanto-in-memory replicanto-postgres
) | tar -xf -
```

Настройте `JAVA_HOME` на JDK 25. Первый запуск Wrapper скачивает Gradle и зависимости, а первый запуск Compose загружает `postgres:17-alpine`. Команды ниже выполняются из папки с соседними Gradle-проектами на macOS или Linux.

## Запуск двух сервисов

```sh
docker compose -f replicanto-postgres/compose.active-active.yaml up -d --wait
sh replicanto/gradlew -p replicanto-postgres installDist --max-workers=2
```

Откройте два терминала в той же рабочей папке и запустите по одному процессу.

```sh
sh replicanto-postgres/bin/run-replica A
```

```sh
sh replicanto-postgres/bin/run-replica B
```

Compose поднимает PostgreSQL A на `55433` и B на `55434` с отдельными томами. Сервисы слушают `127.0.0.1:58081` и `127.0.0.1:58082`. При необходимости задайте `REPLICANTO_DB_A_PORT`, `REPLICANTO_DB_B_PORT`, `REPLICANTO_HTTP_A_PORT`, `REPLICANTO_HTTP_B_PORT` в соответствующих терминалах перед запуском. Скрипт передаёт JVM стабильный `REPLICANTO_REPLICA_ID`, адрес соседа, HTTP-порт и JDBC-настройки.

При запуске Flyway применяет V1 к бизнес-таблицам, V2 к идентификации хранилища и V3 к общему реестру и журналу CRDT. Hibernate валидирует JPA-маппинг. После успешной проверки и открытия HTTP-порта процесс выводит `READY A 58081` или `READY B 58082`. При перезапуске сервис сверяет свой ID со значением в базе. Для прямого запуска сборки используйте `build/install/replicanto-postgres/bin/replicanto-postgres` и задайте переменные из таблицы.

| Переменная | Значение |
| --- | --- |
| `REPLICANTO_REPLICA_ID` | Устойчивый ID узла, обязателен |
| `REPLICANTO_HTTP_HOST` | Адрес HTTP, по умолчанию `127.0.0.1` |
| `REPLICANTO_HTTP_PORT` | Порт HTTP, обязателен |
| `REPLICANTO_JDBC_URL`, `REPLICANTO_JDBC_USER`, `REPLICANTO_JDBC_PASSWORD` | URL и роль обязательны, пароль по умолчанию пуст |
| `REPLICANTO_DB_SCHEMA` | Схема, по умолчанию `public` |
| `REPLICANTO_PEER_URL` | HTTP-адрес соседнего процесса с портом |
| `REPLICANTO_PEER_URLS` | HTTP-адреса соседей через запятую. Задайте одну из двух переменных для адресов соседей |
| `REPLICANTO_SYNC_AUTO` | Запуск таймера при старте, по умолчанию `false` |
| `REPLICANTO_SYNC_INTERVAL_MS` | Интервал между циклами, по умолчанию 500 мс |
| `REPLICANTO_HTTP_TIMEOUT_MS` | Тайм-аут запроса к соседу, по умолчанию 2000 мс |

`Ctrl+C` останавливает JVM-процесс и закрывает фабрику JPA. Команда `docker compose -f replicanto-postgres/compose.active-active.yaml down` останавливает две БД и сохраняет их тома.

## Проверка четырёх реплик

Профиль `four` добавляет PostgreSQL для C и D на портах `55435` и `55436`. При необходимости переопределите `REPLICANTO_DB_C_PORT` и `REPLICANTO_DB_D_PORT`. Из распакованного архива примера запустите проверку:

```sh
docker compose --profile four -f replicanto-postgres/compose.active-active.yaml up -d --wait
sh replicanto/gradlew -p replicanto-postgres fourReplicaTest --max-workers=2
docker compose --profile four -f replicanto-postgres/compose.active-active.yaml down
```

Тест сам запускает цепочку `A ↔ B ↔ C ↔ D` на свободных HTTP-портах и проверяет независимость всех четырёх кластеров БД. Доставка из A в D проходит только через B и C. При разрыве B–C запись продолжается по обе стороны. После восстановления связи все четыре узла видят конкурентное добавление `I42`. Следующее удаление убирает инцидент на всех узлах, а повтор старого снимка его не возвращает. Отдельная проверка подтверждает, что недоступный сосед не мешает отправке остальным. Полные состояния сверяются через HTTP и JDBC. Отчёт `states.md` и логи находятся в `replicanto-postgres/build/reports/four-replicas/`.

## HTTP-операции

Результаты и тела запросов используют JSON UTF-8. В снимке `activeIncidents` — полный OR-Set v1 с массивами `additions` и `removedTags`. При чтении команды `activeIncidents` содержит только видимые ID. Тело каждого входящего запроса ограничено 4 МиБ.

| Метод и путь | Тело и результат |
| --- | --- |
| `GET /health` | ID готовой реплики |
| `POST /teams` | `id`, `operationId`, `name`, `incidentId` |
| `POST /teams/{id}/activate`, `POST /teams/{id}/close` | `operationId`, `incidentId` |
| `GET /teams/{id}` | UUID, название и видимые инциденты |
| `GET /teams/{id}/snapshot` | Снимок с полями `type`, `id`, `name`, `activeIncidents` |
| `PUT /teams/{id}/snapshot` | Полный снимок команды с UUID из пути. Результат `MERGED` |
| `GET /sync` | Состояние таймера и доступность исходящей доставки |
| `POST /sync/pause`, `POST /sync/resume` | Пауза или возобновление таймера. При паузе текущий цикл успевает завершиться |
| `POST /sync/link` | `{"enabled":false}` выключает исходящую доставку и оставляет локальный API доступным |
| `POST /sync/link` с полем `peer` | Переключает доставку только указанному соседу. Для разрыва в обе стороны выключите связь на обоих концах |
| `POST /sync/run` | Один цикл отправки зафиксированных снимков всем включённым соседям, включая при выключенном таймере. Поле `sent` считает успешные доставки |
| `POST /sync/replay` | Сохранённый снимок. Узел отправляет каждому включённому соседу те же байты |

Для двустороннего ручного обмена вызовите `/sync/run` сначала на A, затем на B. При моделировании разрыва связи выключите исходящую доставку на обоих узлах. После её восстановления запустите ручные циклы или возобновите таймеры. Таймер использует ту же отправку, повторяет цикл при недоступности соседа, а при тайм-ауте подтверждения отправитель сразу делает одну попытку с тем же HTTP-телом. Сетевой отправитель передаёт свой ID в `X-Replicanto-Replica-Id`; получатель проверяет, что ID различаются. При ручном импорте заголовок можно опустить.

Если доставка одному из соседей завершается ошибкой, цикл продолжает отправку другим. Ручной запрос возвращает HTTP 503, когда хотя бы одна доставка не удалась.

Локальная команда возвращает HTTP 200 и `APPLIED` после commit. Повтор с тем же `operationId` и параметрами возвращает HTTP 200 и `ALREADY_APPLIED`. HTTP 409 означает конфликт параметров операции, создание существующего UUID новой операцией, конфликт названия при импорте или совпадение ID встретившихся реплик. HTTP 400 означает ошибку входных данных, в том числе неподдерживаемую версию снимка. HTTP 404 означает отсутствие команды или маршрута. HTTP 503 означает недоступность обмена или исчерпание попыток после гонки первой вставки.

### Пример первого обмена и повтора

```sh
a=http://127.0.0.1:58081
b=http://127.0.0.1:58082
id=00000000-0000-4000-8000-000000000042
curl -fsS -H 'Content-Type: application/json' -d '{
  "id":"00000000-0000-4000-8000-000000000042",
  "operationId":"00000000-0000-4000-8000-000000000101",
  "name":"Дежурная команда",
  "incidentId":"I42"
}' "$a/teams"
curl -fsS "$a/teams/$id/snapshot" -o first-snapshot.json
curl -fsS -X POST "$a/sync/run"
curl -fsS -H 'Content-Type: application/json' --data-binary @first-snapshot.json "$a/sync/replay"
curl -fsS "$b/teams/$id"
```

## Интеграционные тесты

С этими двумя контейнерами выполните из рабочей папки следующий прогон.

```sh
export REPLICANTO_JDBC_URL=jdbc:postgresql://127.0.0.1:55433/replicanto
sh replicanto/gradlew -p replicanto-postgres test activeActiveTest :replicanto:build :replicanto:checkKotlinAbi --max-workers=2
sh replicanto/gradlew -p replicanto/examples/quickstart test --max-workers=2
sh replicanto/gradlew -p replicanto-in-memory test --max-workers=2
```

`test` проверяет адаптер на одной PostgreSQL и может отдельно работать с прежним `compose.yaml` на порту `55432`. Если переменная `REPLICANTO_JDBC_URL` не задана, он использует этот порт. Тесты на одной БД проверяют создание и откат, атомарность локальных операций, импорт и экспорт, вызов из Java и конкурентные транзакции. У каждого теста отдельная временная схема.

`activeActiveTest` собирает дистрибутив и запускает его двумя отдельными JVM-процессами. Задача выбирает свободные HTTP-порты, создаёт тестовые схемы на двух PostgreSQL и проверяет, что кластеры различаются. Для отдельных БД можно задать `REPLICANTO_JDBC_A_URL` и `REPLICANTO_JDBC_B_URL`. Тестовые роли из Compose имеют права создания схемы и чтения `pg_control_system()`. Задача останавливает только запущенные ею процессы и удаляет свои тестовые схемы.

Шаги 0–13 проверяются вручную инициируемыми доставками. Тесты отдельно воспроизводят восстановление обмена по таймеру, потерю HTTP-ответа после commit, конфликтующий ID реплики и ошибки запросов. JUnit XML находятся в `build/test-results/test/` и `build/test-results/activeActiveTest/`. Измеренные состояния, снимки и логи двух JVM — в `build/reports/active-active/`. [Материалы декабрьского релиза](https://github.com/radonious/replicanto/releases/tag/december-stand-2026)

## Результат прогона 24 ноября 2026 года

До реализации сетевого стенда на macOS с Temurin JDK 25.0.2+10 и Gradle Wrapper 9.4.1 прошли четыре интеграционных теста на PostgreSQL 17.12 в Docker и 16 тестов ядра. Flyway применял V1 к временным схемам, Hibernate проверял JPA-маппинг.

## Общий JPA-адаптер OR-Set

`HibernateOrSetAdapter` выполняет создание, добавление, удаление, чтение и обмен снимками. Приложение регистрирует устойчивый тип сущности, способ получить UUID и обработчики JSON-данных создания. Для каждого поля приложение задаёт устойчивый ID, сериализатор элементов и доступ к видимому множеству. `JpaOrSetRegistry` проверяет JPA-маппинг UUID и уникальность идентификаторов. [Регистрация поля из Java](../replicanto-spring-boot/src/main/java/io/github/radonious/replicanto/springexample/ProjectService.java)

V3 сохраняет снимки и журнал V1/V2, переносит команды Team на ключ `team/UUID/active_incidents` и добавляет общий реестр сущностей. Для каждой прикладной таблицы миграция устанавливает триггер `replicanto_register_entity` на вставку, удаление и смену колонки UUID `id`. Для существующих строк миграция сначала заполняет реестр. PostgreSQL запрещает удаление строки, когда на неё через реестр ссылается снимок или журнал. Таблица и реестр располагаются в одной схеме. [Миграция V3](src/main/resources/db/migration/V3__generalize_crdt_targets.sql)

Вызывающий код управляет транзакцией. Адаптер блокирует `operationId`, сверяет тип, UUID, поле, команду и параметры, затем блокирует существующую строку сущности перед чтением снимка. Доменные поля с подготовленным OR-Set обновляются через адаптер. Для уже существующего пустого поля первое обновление создаёт снимок. Заполненное поле без снимка требует явной миграции исходных данных. Для экспорта используется отдельный контекст чтения, а данные создания должны оставаться устойчивыми. После гонки первой вставки вызывающий код повторяет запрос в новой транзакции с новым `EntityManager`.

Маршруты и формат снимка `Team` сохраняются. Приёмка включает сохранённый JSON декабрьского релиза, миграцию базы с заполненным журналом V2 и проверку одновременной записи. [Проверка на двух JPA-моделях в Spring Boot](../replicanto-spring-boot/README.md#общий-адаптер-на-двух-моделях)

### Обмен дельтами на четырёх репликах

`REPLICANTO_SYNC_MODE=delta` включает отправку дельт OR-Set после первого подтверждённого полного снимка. V5 хранит ревизии и подтверждения соседей в PostgreSQL. При потере подтверждения получателем сервис восстанавливает обмен через полный снимок. Задача `fourReplicaTest` запускает одинаковый сценарий в обоих режимах и сохраняет измерения тел HTTP-запросов и ответов и времени сходимости в `build/reports/four-replicas/pilot.md`.

Для серии парных прогонов используйте задачу `orSetExchangeBenchmark` на том же стенде. Она варьирует размер начального снимка, интервал между записями и доступность связи B–C. Параметры, журналы и CSV сохраняются в `build/reports/or-set-exchange/`. [Инструкция и описание метрик](https://radonious.github.io/replicanto/integrations/hibernate/).
