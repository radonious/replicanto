package io.github.radonious.replicanto.editor

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.radonious.replicanto.CrdtSnapshotJson
import io.github.radonious.replicanto.ReplicatedText
import java.net.InetSocketAddress
import java.sql.DriverManager
import java.util.concurrent.Executors

private const val MAX_REQUEST_BYTES = 1024 * 1024

internal fun main(args: Array<String>) {
    val port = args.firstOrNull()?.toInt() ?: 8080
    val storage = NoteStorage(
        System.getenv("REPLICANTO_NOTE_JDBC_URL") ?: "jdbc:postgresql://127.0.0.1:55432/replicanto",
        System.getenv("REPLICANTO_NOTE_DB_USER") ?: "replicanto",
        System.getenv("REPLICANTO_NOTE_DB_PASSWORD") ?: "replicanto_local",
    )
    storage.initialize()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
    server.executor = Executors.newFixedThreadPool(4)
    server.createContext("/note") { exchange ->
        exchange.use {
            try {
                when {
                    it.requestURI.path != "/note" -> it.respond(404, "")
                    it.requestMethod != "PUT" -> it.respond(405, "")
                    else -> {
                        val bytes = it.requestBody.readNBytes(MAX_REQUEST_BYTES + 1)
                        if (bytes.size > MAX_REQUEST_BYTES) {
                            it.respond(413, "")
                        } else {
                            it.respond(200, storage.merge(bytes.toString(Charsets.UTF_8)))
                        }
                    }
                }
            } catch (_: IllegalArgumentException) {
                it.respond(400, "Недопустимый снимок")
            } catch (failure: java.sql.SQLException) {
                System.err.println(failure.message)
                it.respond(503, "Хранилище недоступно")
            }
        }
    }
    server.start()
    println("http://127.0.0.1:${server.address.port}/note")
}

private fun HttpExchange.respond(status: Int, body: String) {
    val bytes = body.toByteArray(Charsets.UTF_8)
    responseHeaders.set("Content-Type", "application/json; charset=utf-8")
    sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
    if (bytes.isNotEmpty()) responseBody.write(bytes)
}

private class NoteStorage(private val url: String, private val user: String, private val password: String) {
    private val codec = CrdtSnapshotJson.text()

    fun initialize() {
        DriverManager.getConnection(url, user, password).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("""
                    CREATE TABLE IF NOT EXISTS replicanto_editor_note (
                        id integer PRIMARY KEY CHECK (id = 1),
                        snapshot jsonb NOT NULL
                    )
                """.trimIndent())
            }
            connection.prepareStatement("""
                INSERT INTO replicanto_editor_note (id, snapshot)
                VALUES (1, CAST(? AS jsonb)) ON CONFLICT (id) DO NOTHING
            """.trimIndent()).use { statement ->
                statement.setString(1, codec.encode(ReplicatedText("note-server").snapshot()))
                statement.executeUpdate()
            }
        }
    }

    fun merge(source: String): String {
        val incoming = codec.decode(source)
        return DriverManager.getConnection(url, user, password).use { connection ->
            connection.autoCommit = false
            try {
                val snapshot = connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT snapshot FROM replicanto_editor_note WHERE id = 1 FOR UPDATE")
                        .use { rows ->
                            check(rows.next())
                            rows.getString(1)
                        }
                }
                val state = ReplicatedText("note-server")
                state.merge(codec.decode(snapshot))
                state.merge(incoming)
                val updated = codec.encode(state.snapshot())
                connection.prepareStatement("""
                    UPDATE replicanto_editor_note SET snapshot = CAST(? AS jsonb) WHERE id = 1
                """.trimIndent()).use { statement ->
                    statement.setString(1, updated)
                    statement.executeUpdate()
                }
                connection.commit()
                updated
            } catch (failure: Exception) {
                try {
                    connection.rollback()
                } catch (rollback: java.sql.SQLException) {
                    failure.addSuppressed(rollback)
                }
                throw failure
            }
        }
    }
}
