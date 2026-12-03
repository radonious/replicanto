# Быстрый старт на Java и Kotlin

Понадобятся JDK 25, доступ в интернет, логин GitHub в `GITHUB_ACTOR` и классический токен с правом `read:packages` в `GITHUB_TOKEN`. Из корня репозитория запустите примеры с фиксированным пакетом:

```sh
sh ./gradlew -p examples/quickstart test \
  -PreplicantoRepository=https://maven.pkg.github.com/radonious/replicanto \
  -PreplicantoVersion=0.1.0
```

Флаг `-PreplicantoRepository` переключает проект на зависимость из указанного реестра. Для экспериментов с текущими исходниками Replicanto можно выполнить `sh ./gradlew -p examples/quickstart test`.

Оба примера создают две реплики OR-Set. После независимых правок и обмена они видят `I42`. После удаления и повтора старого снимка обе реплики видят пустое множество. Примеры завершаются без вывода. Gradle сообщает `BUILD SUCCESSFUL`, если тесты Java и Kotlin прошли.

[Подключение в стороннем проекте](https://radonious.github.io/replicanto/getting-started/)
