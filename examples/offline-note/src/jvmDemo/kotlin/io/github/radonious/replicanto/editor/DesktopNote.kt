package io.github.radonious.replicanto.editor

import java.nio.file.Path

internal fun main(args: Array<String>) {
    require(args.isNotEmpty()) { "Укажите каталог локальной заметки" }
    val session = openLocalNote(Path.of(args[0]))
    println("Введите read, insert <позиция> <текст>, remove <начало> <конец>, " +
        "replace <начало> <конец> <текст>, sync <URL> или quit.")
    val input = System.`in`.bufferedReader(Charsets.UTF_8)
    for (line in input.lineSequence()) {
        val parts = line.split(' ', limit = 3)
        if (parts[0] == "quit") return
        try {
            when (parts[0]) {
                "read" -> Unit
                "insert" -> session.insert(parts[1].toInt(), parts[2])
                "remove" -> session.remove(parts[1].toInt(), parts[2].toInt())
                "replace" -> {
                    val endAndText = parts.getOrNull(2)?.split(' ', limit = 2)
                    require(endAndText != null && endAndText.size == 2) {
                        "Используйте replace <начало> <конец> <текст>."
                    }
                    session.replace(parts[1].toInt(), endAndText[0].toInt(), endAndText[1])
                }
                "sync" -> session.receive(exchangeNote(parts[1], session.snapshot()))
                else -> error("Неизвестная команда")
            }
            println(session.read())
        } catch (failure: Exception) {
            System.err.println(failure.message)
        }
    }
}
