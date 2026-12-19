# Как обновлять документацию

Руководства лежат в `docs/guides/`, навигация задаётся в `docs/mkdocs.yml`. Контракты публичных классов и методов описываются в KDoc. После проверки крупной задачи или блока с общей приёмкой обновите затронутые руководства и KDoc по фактическому результату. Запускаемые примеры проверяются в сборке `examples/quickstart/`.

Шаблон руководств находится в `docs/theme/`, стили и переключатель темы — в `docs/guides/assets/`. Dokka подключает тот же переключатель через `docs/dokka/`. При изменении оформления проверьте оба раздела, в том числе переходы с выбранной светлой темой.

Код быстрого старта хранится в `examples/quickstart/src/main/`. MkDocs вставляет его на страницу, а тесты `examples/quickstart` выполняют оба примера. Исходники интеграции для сайта хранятся в `examples/`. Задача `springBootExample` упаковывает их вместе с исходниками ядра. После изменения интеграции проверьте запуск из нового архива по опубликованной инструкции.

Код библиотеки разделён на модули в каталогах `replicanto-core/`, `replicanto-sync/` и `replicanto-hibernate/`. Ядро подключено как Gradle-проект `:replicanto`, а проверяемый эталон JVM ABI хранится в `replicanto-core/gradle/abi/`. Корневой проект задаёт общие настройки сборки, публикации и документации.

## Локальная проверка

Используйте JDK из `.java-version` и Python 3.13. Из корня репозитория создайте виртуальное окружение:

```sh
python3 -m venv .venv
source .venv/bin/activate
python -m pip install -r docs/requirements.txt
sh ./gradlew buildDocumentation
python -m http.server --bind 127.0.0.1 --directory build/docs-site 8000
```

В PowerShell для активации окружения используйте `.\.venv\Scripts\Activate.ps1`, для сборки — `.\gradlew.bat buildDocumentation`.

Откройте [локальный сайт](http://127.0.0.1:8000/). В `build/docs-site/api/` находится справочник Dokka. Для проверки только руководств выполните `mkdocs build --strict --config-file docs/mkdocs.yml`.

## Публикация

Workflow `Documentation` собирает сайт в pull request. После обновления `main` он публикует готовую сборку в GitHub Pages. Для первого запуска в настройках репозитория выберите **Pages → Build and deployment → Source → GitHub Actions**. Для приватного репозитория доступность Pages зависит от [тарифа GitHub](https://docs.github.com/en/pages/getting-started-with-github-pages/configuring-a-publishing-source-for-your-github-pages-site).

## Выпуск пакетов

Workflow `JVM tests and packages` собирает `io.github.radonious:replicanto`, `io.github.radonious:replicanto-sync` и `io.github.radonious:replicanto-hibernate` с одной версией. Адаптер подтягивает модуль синхронизации и ядро транзитивно. Сначала workflow проверяет пакеты из проверочного Maven-репозитория в независимых проектах. Затем он публикует SNAPSHOT из `main` или фиксированную версию по тегу `v<версия>` и повторяет проверки через GitHub Packages. В CI используется встроенный `GITHUB_TOKEN`. [Подключение адаптера](../integrations/hibernate.md)

GitHub Packages получает JVM JAR, JAR с исходниками, Maven POM и метаданные Gradle всех трёх модулей. Для подключения нужна Java 25. Примеры Spring Boot, PostgreSQL и Kotlin Multiplatform запускаются из исходников репозитория.

Для проверки фиксированной версии до выпуска выполните из корня репозитория:

```sh
version=0.1.1-alpha.1
sh ./gradlew --no-daemon "-PreplicantoVersion=$version" \
  build :replicanto:checkKotlinAbi \
  :replicanto:publishReplicantoPublicationToVerificationRepository \
  :replicanto-sync:publishSyncPublicationToVerificationRepository \
  :replicanto-hibernate:publishHibernatePublicationToVerificationRepository
verification_repo="$PWD/build/verification-repository"
consumer_dir="$(mktemp -d)"
for example in quickstart replicanto-spring-boot replicanto-postgres; do
  mkdir "$consumer_dir/$example"
  cp -R "examples/$example/build.gradle.kts" "examples/$example/settings.gradle.kts" \
    "examples/$example/src" "$consumer_dir/$example/"
done
sh ./gradlew --no-daemon -p "$consumer_dir/quickstart" \
  "-PreplicantoVersion=$version" "-PreplicantoRepository=$verification_repo" test
```

Для проверки Hibernate запустите PostgreSQL по [инструкции стенда](../integrations/hibernate.md#spring-boot) и выполните из того же терминала:

```sh
sh ./gradlew --no-daemon -p "$consumer_dir/replicanto-spring-boot" \
  "-PreplicantoVersion=$version" "-PreplicantoRepository=$verification_repo" \
  test --tests '*AutomaticOrSetTest'
```

Обе проверки берут пакеты из локального Maven-репозитория. Для выпуска отправьте тег `v<версия>` на проверенный коммит. Actions опубликует отсутствующие пакеты, проверит принадлежность уже опубликованных фиксированных пакетов тому же коммиту и заново выполнит потребительские тесты через GitHub Packages. Успешные шаги `Verify the published dependency` и `Verify the published Hibernate adapter with PostgreSQL` подтверждают установку обеих зависимостей. Запись GitHub Releases создаётся отдельно от публикации Maven-пакетов.

Приёмка JVM-пакета в чистом проекте прогоняет публичные операции, кодеки и слияние всех шести CRDT из Java и Kotlin. Перед выпуском проверьте также сборку сайта с руководствами и сквозные сценарии из релизного коммита: четыре реплики OR-Set, Spring Boot с аннотированными полями и общую заметку на трёх клиентах.
