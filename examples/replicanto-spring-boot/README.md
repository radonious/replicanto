# Replicanto со Spring Boot, Hibernate и PostgreSQL

Пример на Java 25 использует Spring MVC, Spring Data JPA, Hibernate, Flyway и PostgreSQL. Spring управляет транзакциями и предоставляет `EntityManager`. Сервис вызывает существующий `HibernateIncidentAdapter`, а тот сохраняет видимые инциденты, полный OR-Set и журнал локальных операций в одной транзакции. Исходники библиотеки и адаптера подключаются как соседние Gradle-сборки.

- [IncidentService](src/main/java/io/github/radonious/replicanto/springexample/IncidentService.java) показывает вызовы адаптера через `@Transactional`.
- [IncidentController](src/main/java/io/github/radonious/replicanto/springexample/IncidentController.java) показывает локальные команды и перенос полного снимка по JSON.
- [application.yml](src/main/resources/application.yml) задаёт настройки подключения и миграций. Flyway применяет миграции из проекта `replicanto-postgres`, Hibernate проверяет схему при старте.

Адаптер в примере рассчитан на команду `Team` и набор активных инцидентов. Сам OR-Set доступен отдельно через публичный API библиотеки.

## Запуск двух реплик

Распакуйте [исходный архив интеграций](https://radonious.github.io/replicanto/downloads/replicanto-spring-boot.zip) в пустую папку. Понадобятся JDK 25 с настроенным `JAVA_HOME` и Docker с Compose. Из папки с тремя распакованными сборками запустите PostgreSQL и соберите приложение.

```sh
docker compose -f replicanto-postgres/compose.active-active.yaml up -d --wait
sh replicanto/gradlew -p replicanto-spring-boot bootJar --max-workers=2
```

Пример явно регистрирует `AutomaticOrSet` в Hibernate. Маршрут `POST /projects/managed` принимает `id`, `name` и начальный список `labels`. Маршрут `POST /projects/{id}/managed-labels` принимает наборы `add` и `remove`. Сервис меняет управляемый `Set` внутри транзакции, а адаптер сохраняет OR-Set. Для передачи используйте прежние маршруты снимков. Проверочный сценарий запускает этот путь рядом с явными командами. [Документация интеграции](https://radonious.github.io/replicanto/integrations/hibernate/)

Запустите A и B в двух терминалах из той же папки. У каждого процесса свой контейнер PostgreSQL. Пример использует схему `spring_boot_demo` в обеих БД. Сохраняйте тот же ID при повторном запуске на той же БД.

```sh
REPLICANTO_REPLICA_ID=A REPLICANTO_HTTP_PORT=58091 \
REPLICANTO_JDBC_URL=jdbc:postgresql://127.0.0.1:55433/replicanto \
"$JAVA_HOME/bin/java" -jar replicanto-spring-boot/build/libs/replicanto-spring-boot.jar
```

```sh
REPLICANTO_REPLICA_ID=B REPLICANTO_HTTP_PORT=58092 \
REPLICANTO_JDBC_URL=jdbc:postgresql://127.0.0.1:55434/replicanto \
"$JAVA_HOME/bin/java" -jar replicanto-spring-boot/build/libs/replicanto-spring-boot.jar
```

Переопределить роль, пароль или схему можно через `REPLICANTO_JDBC_USER`, `REPLICANTO_JDBC_PASSWORD` и `REPLICANTO_DB_SCHEMA`. HTTP слушает только `127.0.0.1`.

## Конкурентные правки и обмен

В третьем терминале создайте команду на A и дважды передайте первый снимок на B. Команда и идентификаторы операций генерируются заново для каждого прогона.

```sh
a=http://127.0.0.1:58091
b=http://127.0.0.1:58092
team=$(uuidgen)
create=$(uuidgen)
first_close=$(uuidgen)
activate=$(uuidgen)
second_close=$(uuidgen)
snapshots=$(mktemp -d)

curl -fsS -H 'Content-Type: application/json' \
  -d "{\"id\":\"$team\",\"operationId\":\"$create\",\"name\":\"Дежурная команда\",\"incidentId\":\"email-outage\"}" \
  "$a/teams"
curl -fsS "$a/teams/$team/snapshot" -o "$snapshots/first.json"
for attempt in 1 2; do
  curl -fsS -X PUT -H 'Content-Type: application/json' \
    --data-binary @"$snapshots/first.json" "$b/teams/$team/snapshot"
done
```

Закройте инцидент на A, а на B активируйте его повторно, пока снимки не передаются. После обмена A снова показывает `email-outage`, потому что активация B получила новую метку.

```sh
command() {
  curl -fsS -H 'Content-Type: application/json' \
    -d "{\"operationId\":\"$3\",\"incidentId\":\"email-outage\"}" "$1/teams/$team/$2"
}
deliver() {
  curl -fsS -X PUT -H 'Content-Type: application/json' \
    --data-binary @"$2" "$1/teams/$team/snapshot"
}

command "$a" close "$first_close"
command "$b" activate "$activate"
curl -fsS "$a/teams/$team/snapshot" -o "$snapshots/from-a.json"
deliver "$b" "$snapshots/from-a.json"
curl -fsS "$b/teams/$team/snapshot" -o "$snapshots/before-second-close.json"
deliver "$a" "$snapshots/before-second-close.json"
curl -fsS "$a/teams/$team"
```

Закройте инцидент после слияния, передайте удаление на B и повторите старый снимок на обеих репликах. Оба ответа должны содержать `"activeIncidents":[]`.

```sh
command "$a" close "$second_close"
curl -fsS "$a/teams/$team/snapshot" -o "$snapshots/final.json"
deliver "$b" "$snapshots/final.json"
deliver "$a" "$snapshots/before-second-close.json"
deliver "$b" "$snapshots/before-second-close.json"
curl -fsS "$a/teams/$team"
curl -fsS "$b/teams/$team"
```

Снимок содержит UUID и название команды вместе с версиями добавлений и метками удаления. В примере доставкой управляют команды выше. [Основной стенд](../replicanto-postgres/README.md) дополнительно поддерживает автоматический обмен.

## Общий адаптер на двух моделях

`Team.activeIncidents` и `Project.labels` используют один Hibernate-адаптер OR-Set. У `Project` свой JPA-маппинг, обработчик данных создания, регистрация поля и HTTP-ресурс. Flyway применяет общие V1–V3 и V4 с таблицей проекта. Для Spring Boot используйте отдельную схему, например заданную по умолчанию `spring_boot_demo`. [Регистрация Project](src/main/java/io/github/radonious/replicanto/springexample/ProjectService.java)

| Запрос | Тело или результат |
| --- | --- |
| `POST /projects` | `id`, `operationId`, `name` и начальная `label` |
| `POST /projects/{id}/add-label` и `POST /projects/{id}/remove-label` | `operationId` и `label` |
| `GET /projects/{id}` | UUID, название и видимые метки |
| `GET /projects/{id}/snapshot` | `type`, `id`, `field`, `creation` и полный OR-Set в `state` |
| `PUT /projects/{id}/snapshot` | Снимок проекта. Успешный импорт возвращает HTTP 204 |

В случае конфликта первичного ключа при двух первых доставках Spring Boot возвращает HTTP 503. Повтор запроса открывает новую транзакцию и сливает снимок с уже созданной строкой.

Из общей рабочей папки при запущенных двух PostgreSQL соберите `bootJar`, затем выполните проверочный сценарий. Нужны Python 3.10+ и `psql` в `PATH`. При необходимости задайте путь к `psql` через `REPLICANTO_PSQL`. Тест запускает два процесса на свободных HTTP-портах и очищает созданные им схемы.

```sh
sh replicanto/gradlew -p replicanto-spring-boot bootJar --max-workers=2
python3 replicanto-spring-boot/bin/verify-stand.py
```

В сценарии списка покупок обе реплики стартуют с молоком. Одна вычёркивает молоко, другая добавляет яблоки. После обмена поле `labels` на обоих узлах равно `["apples"]`.

Сценарий принимает прежний снимок `Team` и создаёт `Project` с таким же UUID. Затем проверяет слияние, повтор старого снимка, отказ при конфликте ID операции, откат при сбое записи журнала, гонку двух первых доставок и пересечение локальной записи с входящим снимком. Через `psql` проверки сверяют JSONB и журнал с ответами двух HTTP API.

### Регистрация OR-Set по аннотациям

`Project` использует `@ReplicatedEntity` и `@ReplicatedOrSet` на поле `labels`. `ProjectService` получает имена из JPA-метамодели через `JpaReplicatedEntity.fromAnnotations` и `JpaOrSetField.fromAnnotatedStrings`, передаёт методы чтения и записи поля и обработчики создания проекта. Проверочный сценарий использует зарегистрированное поле при локальных изменениях и при обмене снимками.
