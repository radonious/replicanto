package io.github.radonious.replicanto.editor

import io.github.radonious.replicanto.CrdtSnapshotJson
import java.nio.file.Files

/** Проверяет конкурентные офлайн-правки на пустом сервере. */
internal fun main(args: Array<String>) {
    val endpoint = args.firstOrNull() ?: "http://127.0.0.1:8080/note"
    val directory = Files.createTempDirectory("replicanto-note-demo-")
    try {
        val firstDirectory = directory.resolve("a")
        val secondDirectory = directory.resolve("b")
        var first = openLocalNote(firstDirectory)
        val second = openLocalNote(secondDirectory)

        fun sync(session: OfflineTextSession) {
            session.receive(exchangeNote(endpoint, session.snapshot()))
        }

        sync(first)
        check(first.read().isEmpty()) { "Для проверки нужен сервер с пустой заметкой." }
        first.insert(0, "Купить 🔑")
        sync(first)
        sync(second)
        check(first.read() == second.read())

        first.replace(7, 8, "билеты на поезд")
        second.insert(8, ", взять паспорт")
        first = openLocalNote(firstDirectory)
        check(first.read() == "Купить билеты на поезд")
        check(second.read() == "Купить 🔑, взять паспорт")
        println("Локальная правка восстановлена при повторном открытии.")

        sync(first)
        sync(second)
        sync(first)
        val expected = "Купить билеты на поезд, взять паспорт"
        check(first.read() == expected && second.read() == expected)
        val codec = CrdtSnapshotJson.text()
        check(codec.decode(first.snapshot()) == codec.decode(second.snapshot()))
        println("Оба клиента сошлись: $expected")
    } finally {
        directory.toFile().deleteRecursively()
    }
}
