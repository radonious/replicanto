# Как обновлять документацию

Руководства лежат в `docs/`, навигация задаётся в `mkdocs.yml`. Контракты публичных классов и методов описываются в KDoc. После проверки крупной задачи или блока с общей приёмкой обновите затронутые руководства и KDoc по фактическому результату. Запускаемые примеры проверяются в сборке `consumer/`.

Шаблон руководств находится в `docs-theme/`, стили и переключатель темы — в `docs/assets/`. Dokka подключает тот же переключатель через `dokka-templates/`. При изменении оформления проверьте оба раздела, в том числе переходы с выбранной светлой темой.

Код быстрого старта хранится в `consumer/src/main/`. MkDocs вставляет его на страницу, а тесты `consumer` выполняют оба примера из собранного бинарного дистрибутива. Исходники интеграции для сайта хранятся в `examples/`. Задача `springBootExample` упаковывает их вместе с исходниками ядра. После изменения интеграции проверьте запуск из нового архива по опубликованной инструкции.

## Локальная проверка

Используйте JDK из `.java-version` и Python 3.13. Из корня репозитория создайте виртуальное окружение:

```sh
python3 -m venv .venv
source .venv/bin/activate
python -m pip install -r docs-requirements.txt
sh ./gradlew buildDocumentation
python -m http.server --bind 127.0.0.1 --directory build/docs-site 8000
```

В PowerShell для активации окружения используйте `.\.venv\Scripts\Activate.ps1`, для сборки — `.\gradlew.bat buildDocumentation`.

Откройте [локальный сайт](http://127.0.0.1:8000/). В `build/docs-site/api/` находится справочник Dokka. Для проверки только руководств выполните `mkdocs build --strict`.

## Проверка потребителя { #consumer-verification }

Из корня Replicanto соберите дистрибутив и запустите Java- и Kotlin-тесты в чистой папке.

```sh
sh ./gradlew jvmDistribution
consumer_dir="$(mktemp -d)"
cp -R consumer/src consumer/*.gradle.kts "$consumer_dir/"
unzip -q build/distributions/replicanto-jvm.zip -d "$consumer_dir"
sh ./gradlew -p "$consumer_dir" test
```

На Windows создайте пустую папку, скопируйте в неё `consumer/src` и оба файла `consumer/*.gradle.kts`, распакуйте в ту же папку ZIP и выполните `.\gradlew.bat -p ПУТЬ_К_ПАПКЕ test` из корня Replicanto. Gradle загружает плагины и тестовые зависимости при первом запуске.

## Публикация

Workflow `Documentation` собирает сайт в pull request. После обновления `main` он публикует готовую сборку в GitHub Pages. Для первого запуска в настройках репозитория выберите **Pages → Build and deployment → Source → GitHub Actions**. Для приватного репозитория доступность Pages зависит от [тарифа GitHub](https://docs.github.com/en/pages/getting-started-with-github-pages/configuring-a-publishing-source-for-your-github-pages-site).
