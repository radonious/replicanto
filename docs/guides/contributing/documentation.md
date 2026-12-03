# Как обновлять документацию

Руководства лежат в `docs/guides/`, навигация задаётся в `docs/mkdocs.yml`. Контракты публичных классов и методов описываются в KDoc. После проверки крупной задачи или блока с общей приёмкой обновите затронутые руководства и KDoc по фактическому результату. Запускаемые примеры проверяются в сборке `examples/quickstart/`.

Шаблон руководств находится в `docs/theme/`, стили и переключатель темы — в `docs/guides/assets/`. Dokka подключает тот же переключатель через `docs/dokka/`. При изменении оформления проверьте оба раздела, в том числе переходы с выбранной светлой темой.

Код быстрого старта хранится в `examples/quickstart/src/main/`. MkDocs вставляет его на страницу, а тесты `examples/quickstart` выполняют оба примера. Исходники интеграции для сайта хранятся в `examples/`. Задача `springBootExample` упаковывает их вместе с исходниками ядра. После изменения интеграции проверьте запуск из нового архива по опубликованной инструкции.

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

Workflow `JVM tests and packages` сначала проверяет ядро и подключение через тестовый Maven-репозиторий в чистом проекте. После успешной проверки он публикует SNAPSHOT из `main` или фиксированную версию по тегу `v<версия>`, затем повторяет потребительские тесты через GitHub Packages. Для публикации workflow использует встроенный `GITHUB_TOKEN`.


Публикуемый модуль — `io.github.radonious:replicanto`. GitHub Packages получает JVM JAR, JAR с исходниками, Maven POM и метаданные Gradle. Оба JAR включают `META-INF/LICENSE`. JVM-артефакт требует Java 25. Примеры Spring Boot, PostgreSQL и Kotlin Multiplatform запускаются из исходников репозитория.

Для проверки фиксированной версии до выпуска выполните из корня репозитория:

```sh
version=0.1.0-alpha.1
sh ./gradlew --no-daemon "-PreplicantoVersion=$version" \
  build checkKotlinAbi publishReplicantoPublicationToVerificationRepository
consumer_dir="$(mktemp -d)"
cp examples/quickstart/build.gradle.kts examples/quickstart/settings.gradle.kts "$consumer_dir/"
cp -R examples/quickstart/src "$consumer_dir/"
sh ./gradlew --no-daemon -p "$consumer_dir" \
  "-PreplicantoVersion=$version" "-PreplicantoRepository=$PWD/build/verification-repository" test
```

Команды проверяют сборку, метаданные и установку фиксированной версии без авторизации в GitHub. Для выпуска отправьте тег `v<версия>` на проверенный коммит. Actions проверит, что координаты свободны, опубликует пакет и повторит тесты потребителей уже через GitHub Packages. Успешный запуск `publish` подтверждает выпуск.

Приёмка JVM-пакета в чистом проекте прогоняет публичные операции, кодеки и слияние всех шести CRDT из Java и Kotlin. Перед выпуском проверьте также сборку сайта с руководствами и сквозные сценарии из релизного коммита: четыре реплики OR-Set, Spring Boot с аннотированными полями и общую заметку на трёх клиентах.
