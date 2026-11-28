# Быстрый старт

Для подключения нужен JDK 25 или новее. <a href="../downloads/replicanto-jvm.zip" download>Скачайте JVM-дистрибутив Replicanto</a>, распакуйте его и перенесите папку `libs/replicanto/` в корень своего проекта. В ZIP лежат обычный JAR библиотеки и отдельные JAR её зависимостей.

Чтобы собрать тот же комплект из исходников Replicanto, выполните команду из корня репозитория. Архив появится в `build/distributions/replicanto-jvm.zip`.

```sh
sh ./gradlew jvmDistribution
```

В `build.gradle.kts` приложения укажите локальные файлы.

```kotlin
dependencies {
    implementation(fileTree("libs/replicanto") { include("*.jar") })
}
```

В примере две реплики расходятся, пока обмен остановлен. A удаляет известное добавление, B независимо добавляет тот же элемент. После обмена новый тег B сохраняет элемент на обеих репликах.

## Kotlin

<!-- quick-start:kotlin -->

## Java

<!-- quick-start:java -->

В обоих примерах после первого обмена на двух репликах остаётся `I42`. После второго удаления и повторной доставки старого снимка оба множества пусты. Примеры завершаются без вывода, если все проверки выполнены.

Пример Java можно выполнить с JDK и распакованными JAR. Сохраните код как `QuickStartJava.java` в своём проекте.

```sh
javac -cp "libs/replicanto/*" -d classes QuickStartJava.java
java -cp "classes:libs/replicanto/*" io.github.radonious.replicanto.consumer.QuickStartJava
```

В Windows используйте разделитель `;` между двумя элементами classpath в команде `java`. [Проверка дистрибутива в независимом проекте](contributing/documentation.md#consumer-verification)
