# Hibernate, PostgreSQL и Spring Boot

Декабрьский пример Replicanto показывает работу с JPA-сущностью `Team` и полем активных инцидентов. Два сервиса работают с отдельными PostgreSQL и обмениваются полными снимками по HTTP. Первый снимок создаёт отсутствующую команду, последующие доставки сливают состояние её OR-Set.

## Границы транзакции

Локальная команда в одной транзакции меняет видимое поле, сохраняет полный снимок и пишет запись с `operationId` в журнал. Повтор завершённой команды с теми же параметрами возвращает результат идемпотентной обработки. Откат отменяет запись во всех трёх местах. При импорте снимка блокировка строки сущности согласует слияние с локальной записью. Подтверждение HTTP отправляется после commit.

## Базовый PostgreSQL-стенд

Скачайте исходный архив из [декабрьского prerelease](https://github.com/radonious/replicanto/releases/tag/december-stand-2026) и распакуйте его в отдельный каталог. Выполните инструкции в `replicanto-postgres/README.md`. Они содержат команды запуска и ожидаемые состояния обеих БД при конкурентном удалении и повторном добавлении.

## Общий JPA-адаптер

В отдельных проектах `replicanto-postgres` и `replicanto-spring-boot` проверен общий адаптер для `Team.activeIncidents` и `Project.labels`. Приложение регистрирует JPA-класс, UUID, стабильные идентификаторы сущности и поля, сериализатор элементов и обработчики создания сущности и обновления видимого множества.

Транзакцией управляет приложение. При гонке двух первых доставок проигравшая вставка откатывается, а повтор импорта выполняется в новой транзакции с новым `EntityManager`. Миграция V3 переносит прежние снимки и журнал в общее хранилище. Пример Spring Boot использует V4 для таблицы проекта.

## Запуск Spring Boot из исходного архива

Скачайте `replicanto-spring-boot.zip` из раздела **Artifacts** последнего успешного запуска [Documentation для `main`](https://github.com/radonious/replicanto/actions/workflows/documentation.yml?query=branch%3Amain+is%3Asuccess). Для скачивания войдите в GitHub под аккаунтом с доступом на чтение репозитория. ZIP содержит три соседние Gradle-сборки, Compose-файл для двух PostgreSQL и проверочный сценарий.

Понадобятся JDK 25 с настроенным `JAVA_HOME`, Docker с Compose, Python 3.10+ и клиент `psql` в `PATH`. Для первой сборки Gradle требуется доступ к интернету. Распакуйте архив в пустую папку и выполните из неё:

```sh
docker compose -p replicanto-spring-guide -f replicanto-postgres/compose.active-active.yaml up -d --wait
sh replicanto/gradlew -p replicanto-spring-boot bootJar --max-workers=2
python3 replicanto-spring-boot/bin/verify-stand.py
```

На Windows используйте `.\replicanto\gradlew.bat` для сборки и `py -3` для запуска сценария. По умолчанию PostgreSQL слушает порты `55433` и `55434` на localhost. Если они заняты, задайте другие значения `REPLICANTO_DB_A_PORT` и `REPLICANTO_DB_B_PORT` в том же терминале до запуска Compose. Если `psql` установлен вне `PATH`, задайте полный путь в `REPLICANTO_PSQL`.

Сценарий сам запускает два Spring Boot-процесса на свободных HTTP-портах. После конфликтующих изменений обе реплики видят метку `urgent`. После повторного удаления и доставки старого снимка оба множества меток остаются пустыми. Сценарий также сверяет JSONB и журнал операций в обеих БД. При успехе он выводит `Приёмка Spring Boot на двух PostgreSQL прошла`, останавливает процессы и удаляет временные схемы.

Остановите контейнеры примера после проверки:

```sh
docker compose -p replicanto-spring-guide -f replicanto-postgres/compose.active-active.yaml down
```
