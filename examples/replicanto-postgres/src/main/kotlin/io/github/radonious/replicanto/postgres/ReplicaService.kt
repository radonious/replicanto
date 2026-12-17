package io.github.radonious.replicanto.postgres

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.radonious.replicanto.CrdtSnapshotJson
import io.github.radonious.replicanto.OrSet
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

internal data class ReplicaConfig(
    val replicaId: String,
    val host: String,
    val port: Int,
    val jdbcUrl: String,
    val jdbcUser: String,
    val jdbcPassword: String,
    val schema: String,
    val peerUrls: List<URI>,
    val exchangeInterval: Duration,
    val automaticExchange: Boolean,
    val httpTimeout: Duration,
    val deltaExchange: Boolean,
    val legacyProtocol: Boolean,
) {
    companion object {
        fun fromEnv(env: Map<String, String>): ReplicaConfig {
            fun required(name: String): String = requireNotNull(env[name]?.takeIf { it.isNotBlank() }) {
                "Задайте $name."
            }

            val id = required("REPLICANTO_REPLICA_ID")
            val port = required("REPLICANTO_HTTP_PORT").toInt()
            val schema = env["REPLICANTO_DB_SCHEMA"] ?: "public"
            val singlePeer = env["REPLICANTO_PEER_URL"]
            val peerList = env["REPLICANTO_PEER_URLS"]
            require(singlePeer == null || peerList == null) { "Задайте REPLICANTO_PEER_URL или REPLICANTO_PEER_URLS." }
            val peers = (peerList?.split(',') ?: listOfNotNull(singlePeer)).map(::peerAddress)
            require(peers.distinct().size == peers.size) { "Адреса соседей должны различаться." }
            val interval = (env["REPLICANTO_SYNC_INTERVAL_MS"] ?: "500").toLong()
            val automatic = env["REPLICANTO_SYNC_AUTO"]?.toBooleanStrict() ?: false
            val mode = env["REPLICANTO_SYNC_MODE"] ?: "full"
            require(mode == "full" || mode == "delta") { "Режим обмена должен быть full или delta." }
            val protocol = env["REPLICANTO_SYNC_PROTOCOL"] ?: "peer"
            require(protocol == "peer" || protocol == "legacy") { "Протокол обмена должен быть peer или legacy." }
            val timeout = (env["REPLICANTO_HTTP_TIMEOUT_MS"] ?: "2000").toLong()
            require(port in 0..65535)
            require(schema.matches(Regex("[a-z_][a-z0-9_]{0,62}"))) { "Некорректное имя схемы." }
            require(interval > 0 && timeout > 0) { "Интервал и тайм-аут должны быть положительными." }
            require(!automatic || peers.isNotEmpty()) { "Для таймера задайте адрес соседа." }
            return ReplicaConfig(
                id, env["REPLICANTO_HTTP_HOST"] ?: "127.0.0.1", port,
                required("REPLICANTO_JDBC_URL"), required("REPLICANTO_JDBC_USER"),
                env["REPLICANTO_JDBC_PASSWORD"] ?: "", schema, peers,
                Duration.ofMillis(interval), automatic, Duration.ofMillis(timeout), mode == "delta", protocol == "legacy",
            )
        }
    }
}

internal fun peerAddress(source: String): URI {
    val address = URI.create(source.trim())
    require(address.scheme == "http" && address.host != null && address.port in 1..65535) {
        "Адрес соседа должен содержать схему http, хост и порт."
    }
    return address.resolve("/")
}

internal fun main() {
    val config = ReplicaConfig.fromEnv(System.getenv())
    val stopping = CountDownLatch(1)
    val closed = CountDownLatch(1)
    val runtime = Runtime.getRuntime()
    val shutdown = Thread {
        stopping.countDown()
        closed.await()
    }
    runtime.addShutdownHook(shutdown)
    try {
        ReplicaDatabase(config).use { database ->
            SnapshotExchange(config, database).use { exchange ->
                Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                    val server = HttpServer.create(InetSocketAddress(config.host, config.port), 0)
                    try {
                        server.executor = executor
                        exchange.peerHandler()?.let { server.createContext(PEER_SYNC_ROUTE, it) }
                        server.createContext("/", ReplicaHttpApi(config, database, exchange)::handle)
                        server.start()
                        exchange.start()
                        println("READY ${config.replicaId} ${server.address.port}")
                        stopping.await()
                    } finally {
                        server.stop(2)
                    }
                }
            }
        }
    } finally {
        closed.countDown()
        if (stopping.count > 0) runtime.removeShutdownHook(shutdown)
    }
}

private data class Response(val status: Int, val body: String, val revision: Long? = null)

private class ReplicaHttpApi(
    private val config: ReplicaConfig,
    private val database: ReplicaDatabase,
    private val sync: SnapshotExchange,
) {
    fun handle(exchange: HttpExchange) = exchange.use {
        val response = try {
            dispatch(exchange)
        } catch (failure: OperationMismatchException) {
            problem(409, failure.message)
        } catch (failure: TeamConflictException) {
            problem(409, failure.message)
        } catch (failure: TeamNotFoundException) {
            problem(404, failure.message)
        } catch (failure: CharacterCodingException) {
            problem(400, "Ожидается JSON в UTF-8.")
        } catch (failure: IllegalArgumentException) {
            problem(400, failure.message)
        } catch (failure: TeamInsertRaceException) {
            problem(503, failure.message)
        } catch (failure: ExchangeUnavailableException) {
            problem(503, failure.message)
        } catch (failure: Exception) {
            failure.printStackTrace(System.err)
            problem(500, "Внутренняя ошибка.")
        }
        val body = response.body.toByteArray(Charsets.UTF_8)
        try {
            response.revision?.let { exchange.responseHeaders.set(SYNC_REVISION_HEADER, it.toString()) }
            exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(response.status, body.size.toLong())
            exchange.responseBody.write(body)
        } catch (_: IOException) {
            // После commit клиент может закрыть соединение и повторить запрос.
        }
    }

    private fun dispatch(exchange: HttpExchange): Response {
        val path = exchange.requestURI.path.trim('/').split('/')
        val method = exchange.requestMethod
        return when {
            method == "GET" && path == listOf("health") ->
                ok(buildJsonObject {
                    put("replicaId", config.replicaId)
                    put("syncProtocol", if (config.legacyProtocol) "legacy" else "peer")
                }.toString())
            method == "POST" && path == listOf("teams") -> create(exchange)
            path.first() == "teams" && path.size in 2..3 -> team(exchange, parseUuid(path[1]), path.getOrNull(2))
            path.first() == "sync" -> sync(exchange, path)
            else -> problem(404, "Маршрут не найден.")
        }
    }

    private fun create(exchange: HttpExchange): Response {
        val payload = jsonObject(exchange.source(), "id", "operationId", "name", "incidentId")
        val teamId = parseUuid(payload.string("id"))
        val operationId = parseUuid(payload.string("operationId"))
        val name = payload.string("name")
        val incident = payload.string("incidentId")
        return command(database.transaction(retryInsert = true) { it.create(teamId, operationId, name, incident) })
    }

    private fun team(exchange: HttpExchange, id: UUID, action: String?): Response {
        return when (exchange.requestMethod to action) {
            "GET" to null -> {
                val view = database.transaction { it.read(id) } ?: throw TeamNotFoundException(id)
                ok(buildJsonObject {
                    put("id", view.teamId.toString())
                    put("name", view.name)
                    put("activeIncidents", Json.encodeToJsonElement(view.activeIncidents))
                }.toString())
            }
            "GET" to "snapshot" -> {
                val snapshot = database.transaction { it.exportSnapshot(id) } ?: throw TeamNotFoundException(id)
                ok(TeamSnapshotJson.encode(snapshot))
            }
            "PUT" to "snapshot" -> {
                if (exchange.requestHeaders.getFirst(REPLICA_ID_HEADER) == config.replicaId.headerValue()) {
                    return problem(409, "Идентификаторы отправителя и получателя должны различаться.")
                }
                val snapshot = TeamSnapshotJson.decode(exchange.source())
                require(snapshot.teamId == id) { "UUID в пути и снимке должны совпадать." }
                val revision = exchange.syncRevision()
                if (revision == null) {
                    database.transaction(retryInsert = true) { it.importSnapshot(snapshot) }
                } else {
                    val sender = exchange.syncSender()
                    database.syncTransaction { manager, adapter ->
                        adapter.importSnapshot(snapshot)
                        manager.flush()
                        manager.recordReceivedRevision(config.schema, sender, id, revision)
                    }
                }
                Response(200, """{"result":"MERGED"}""", revision)
            }
            "PUT" to "delta" -> receiveDelta(exchange, id)
            "POST" to "activate", "POST" to "close" -> {
                val payload = jsonObject(exchange.source(), "operationId", "incidentId")
                val operationId = parseUuid(payload.string("operationId"))
                val incident = payload.string("incidentId")
                command(database.transaction {
                    if (action == "activate") it.activate(id, operationId, incident) else it.close(id, operationId, incident)
                })
            }
            else -> problem(404, "Маршрут не найден.")
        }
    }

    private fun receiveDelta(exchange: HttpExchange, id: UUID): Response {
        val sender = exchange.syncSender()
        val revision = requireNotNull(exchange.syncRevision()) { "Требуется ревизия дельты." }
        val base = exchange.requestHeaders.getFirst(SYNC_BASE_HEADER)?.toLongOrNull()
        require(base != null && base in 1..revision) { "Некорректная базовая ревизия." }
        val delta = DELTA_CODEC.decode(exchange.source())
        val applied = database.syncTransaction { manager, adapter ->
            val received = manager.receivedRevision(config.schema, sender, id) ?: 0L
            val stored = adapter.exportSnapshot(id)
            if (received < base || stored == null) return@syncTransaction false
            if (received >= revision) return@syncTransaction true
            val joined = OrSet<String>(config.replicaId)
            joined.merge(stored.activeIncidents)
            if (!joined.mergeDelta(delta)) return@syncTransaction false
            adapter.importSnapshot(stored.copy(activeIncidents = joined.snapshot()))
            manager.flush()
            manager.recordReceivedRevision(config.schema, sender, id, revision)
            true
        }
        return if (applied) Response(200, """{"result":"MERGED"}""", revision)
        else problem(412, "Требуется полный снимок.")
    }

    private fun HttpExchange.syncRevision(): Long? = requestHeaders.getFirst(SYNC_REVISION_HEADER)?.let {
        requireNotNull(it.toLongOrNull()?.takeIf { value -> value > 0 }) { "Некорректная ревизия." }
    }

    private fun HttpExchange.syncSender(): String {
        val sender = requestHeaders.getFirst(REPLICA_ID_HEADER)
        require(!sender.isNullOrBlank() && sender != config.replicaId.headerValue()) { "Требуется ID другой реплики." }
        return sender
    }

    private fun sync(exchange: HttpExchange, path: List<String>): Response =
        when (exchange.requestMethod to path.drop(1)) {
            "GET" to emptyList<String>() -> status(sync.status())
            "GET" to listOf("metrics") -> ok(buildJsonObject {
                val metrics = sync.metrics()
                put("sentBytes", metrics.sentBytes)
                put("receivedBytes", metrics.receivedBytes)
                put("fullRequests", metrics.fullRequests)
                put("deltaRequests", metrics.deltaRequests)
            }.toString())
            "POST" to listOf("pause") -> status(sync.setAutomatic(false))
            "POST" to listOf("resume") -> status(sync.setAutomatic(true))
            "POST" to listOf("run") -> ok(buildJsonObject { put("sent", sync.run()) }.toString())
            "POST" to listOf("replay") -> {
                ok(buildJsonObject { put("sent", sync.replay(exchange.source())) }.toString())
            }
            "POST" to listOf("link") -> {
                val payload = jsonObject(exchange.source(), "enabled", optionalFields = setOf("peer"))
                val enabled = (payload["enabled"] as? JsonPrimitive)
                    ?.takeUnless { it.isString }?.booleanOrNull
                    ?: throw IllegalArgumentException("Для enabled нужно логическое значение.")
                val peer = if ("peer" in payload) peerAddress(payload.string("peer")) else null
                status(sync.setLink(enabled, peer))
            }
            else -> problem(404, "Маршрут не найден.")
        }

    private fun HttpExchange.source(): String {
        val bytes = requestBody.readNBytes(MAX_REQUEST_BYTES + 1)
        require(bytes.size <= MAX_REQUEST_BYTES) { "Размер тела превышает $MAX_REQUEST_BYTES байт." }
        return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    }

    private fun status(status: ExchangeStatus): Response = ok(buildJsonObject {
        put("automatic", status.automatic)
        put("linkEnabled", status.linkEnabled)
    }.toString())

    private fun command(result: CommandResult): Response = ok(buildJsonObject { put("result", result.name) }.toString())

    private fun ok(json: String): Response = Response(200, json)

    private fun problem(status: Int, message: String?): Response =
        Response(status, buildJsonObject { put("error", message ?: "Ошибка.") }.toString())

    private companion object {
        val DELTA_CODEC = CrdtSnapshotJson.orSetDeltaForStrings()
        const val MAX_REQUEST_BYTES: Int = 4 * 1024 * 1024
    }
}
