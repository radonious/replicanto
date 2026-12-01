package io.github.radonious.replicanto.editor

import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Открывает локальную заметку. Для каждого клиента выделите отдельный каталог. */
public fun openLocalNote(directory: Path): OfflineTextSession {
    Files.createDirectories(directory)
    val identity = directory.resolve("replica-id")
    val snapshot = directory.resolve("note.json")
    check(Files.exists(identity) || !Files.exists(snapshot)) { "Снимок без идентификатора реплики" }
    if (!Files.exists(identity)) replaceFile(identity, UUID.randomUUID().toString())
    return OfflineTextSession(
        Files.readAllBytes(identity).toString(Charsets.UTF_8),
        if (Files.exists(snapshot)) Files.readAllBytes(snapshot).toString(Charsets.UTF_8) else null,
    ) { replaceFile(snapshot, it) }
}

private fun replaceFile(path: Path, value: String) {
    val temporary = Files.createTempFile(path.parent, ".note-", ".tmp")
    try {
        Files.write(temporary, value.toByteArray(Charsets.UTF_8))
        Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temporary)
    }
}

/** Отправляет JSON-снимок и возвращает зафиксированное состояние сервера. */
public fun exchangeNote(endpoint: String, snapshot: String): String {
    val connection = URI.create(endpoint).toURL().openConnection() as HttpURLConnection
    try {
        connection.requestMethod = "PUT"
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        val bytes = snapshot.toByteArray(Charsets.UTF_8)
        connection.setFixedLengthStreamingMode(bytes.size)
        connection.outputStream.use { it.write(bytes) }
        check(connection.responseCode == 200) { "HTTP ${connection.responseCode}" }
        return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    } finally {
        connection.disconnect()
    }
}
