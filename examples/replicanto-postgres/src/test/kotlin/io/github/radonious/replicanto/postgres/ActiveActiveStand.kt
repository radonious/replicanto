package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.OrSetSnapshot
import io.github.radonious.replicanto.OrSetSnapshotJson
import jakarta.persistence.Persistence
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.io.path.absolutePathString
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

internal val teamId: UUID = UUID.fromString("00000000-0000-4000-8000-000000000042")
internal const val TEAM_NAME: String = "Дежурная команда"

internal class ActiveActiveStand(
    private val evidence: Path,
    bId: String = "B",
    aPeer: Int? = null,
    private val fourReplicas: Boolean = false,
    private val deltaExchange: Boolean = false,
    private val legacyProtocol: Boolean = false,
) : AutoCloseable {
    private val suffix = UUID.randomUUID().toString().replace("-", "")
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
    private val sides = if (fourReplicas) listOf("A", "B", "C", "D") else listOf("A", "B")
    private val ports = generateSequence(::availablePort).distinct().take(sides.size).toList()
    val nodes = sides.mapIndexed { index, side ->
        ReplicaNode(if (side == "B") bId else side, ports[index], StandDatabase(side, "aa_${side.lowercase()}_$suffix"))
    }
    val a = nodes[0]
    val b = nodes[1]

    init {
        nodes.forEachIndexed { index, node ->
            node.peerPorts = listOfNotNull(nodes.getOrNull(index - 1)?.port, nodes.getOrNull(index + 1)?.port)
        }
        if (aPeer != null) a.peerPorts = listOf(aPeer)
        Files.createDirectories(evidence)
    }

    fun start() {
        assertEquals(nodes.size, nodes.map { it.db.clusterId() }.distinct().size,
            "Для каждой реплики нужен отдельный кластер PostgreSQL.")
        nodes.forEach { it.start() }
    }

    override fun close() {
        val cleanup = nodes.map { it::stop } + nodes.map { it.db::clean } + client::close
        var failure: Throwable? = null
        for (action in cleanup) {
            runCatching(action).exceptionOrNull()?.let {
                if (failure == null) failure = it else failure.addSuppressed(it)
            }
        }
        failure?.let { throw it }
    }

    inner class ReplicaNode(id: String, val port: Int, val db: StandDatabase) {
        var id = id
            private set
        private var process: Process? = null
        private var launches = 0
        var peerPorts: List<Int> = emptyList()

        fun start(replicaId: String = id) {
            check(process == null)
            id = replicaId
            val (started, log) = launch(id)
            process = started
            eventually(Duration.ofSeconds(30)) {
                check(started.isAlive) { log.readText() }
                if (!log.readText().lineSequence().any { it == "READY $id $port" }) return@eventually false
                assertEquals(id, json(request("GET", "/health")).string("replicaId"))
                true
            }
        }

        fun assertWrongIdentityRejected() {
            check(process == null)
            val (started, log) = launch("wrong-identity")
            try {
                check(started.waitFor(30, TimeUnit.SECONDS)) { "Сервис не завершился с ошибкой." }
                assertNotEquals(0, started.exitValue())
                check("не совпадает с идентификатором в хранилище" in log.readText()) { log.readText() }
            } finally {
                if (started.isAlive) started.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            }
        }

        private fun launch(replicaId: String): Pair<Process, Path> {
            val distribution = Path.of(System.getProperty("replicanto.test.distribution"))
            val java = Path.of(System.getProperty("java.home"), "bin", "java").absolutePathString()
            val log = evidence.resolve("node-${db.side}-${++launches}.log")
            val process = ProcessBuilder(
                java, "-cp", distribution.resolve("lib/*").absolutePathString(),
                "io.github.radonious.replicanto.postgres.ReplicaServiceKt",
            ).redirectErrorStream(true).redirectOutput(log.toFile())
            process.environment().putAll(
                mapOf(
                    "REPLICANTO_REPLICA_ID" to replicaId,
                    "REPLICANTO_HTTP_HOST" to "127.0.0.1",
                    "REPLICANTO_HTTP_PORT" to "$port",
                    "REPLICANTO_JDBC_URL" to db.url,
                    "REPLICANTO_JDBC_USER" to db.user,
                    "REPLICANTO_JDBC_PASSWORD" to db.password,
                    "REPLICANTO_DB_SCHEMA" to db.schema,
                    "REPLICANTO_SYNC_AUTO" to "false",
                    "REPLICANTO_SYNC_MODE" to if (deltaExchange) "delta" else "full",
                    "REPLICANTO_SYNC_PROTOCOL" to if (legacyProtocol) "legacy" else "peer",
                    "REPLICANTO_SYNC_INTERVAL_MS" to "200",
                    "REPLICANTO_HTTP_TIMEOUT_MS" to "1200",
                ),
            )
            process.environment().remove("REPLICANTO_PEER_URL")
            process.environment().remove("REPLICANTO_PEER_URLS")
            if (fourReplicas) {
                process.environment()["REPLICANTO_PEER_URLS"] = peerPorts.joinToString(",") { "http://127.0.0.1:$it" }
            } else {
                process.environment()["REPLICANTO_PEER_URL"] = "http://127.0.0.1:${peerPorts.single()}"
            }
            return process.start() to log
        }

        fun stop() {
            val running = process ?: return
            process = null
            running.destroy()
            if (!running.waitFor(10, TimeUnit.SECONDS)) {
                check(running.destroyForcibly().waitFor(5, TimeUnit.SECONDS))
            }
        }

        fun request(method: String, path: String, body: String? = null, expect: Int = 200): String {
            val response = client.send(
                HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(expect, response.statusCode(), "$id $method $path: ${response.body()}")
            return response.body()
        }

        fun uri(path: String): URI = URI("http://127.0.0.1:$port$path")

        fun view(): TeamView = json(request("GET", "/teams/$teamId")).let {
            TeamView(parseUuid(it.string("id")), it.string("name"),
                Json.decodeFromString(it.getValue("activeIncidents").toString()))
        }

        fun export(): String = request("GET", "/teams/$teamId/snapshot")

        fun link(enabled: Boolean) {
            assertEquals(enabled, json(request("POST", "/sync/link", """{"enabled":$enabled}"""))["linkEnabled"].toString().toBooleanStrict())
        }

        fun rollbackActivation(assertSnapshotUnchanged: () -> Unit) {
            Persistence.createEntityManagerFactory(
                "replicanto-postgres",
                mapOf(
                    "jakarta.persistence.jdbc.url" to db.url,
                    "jakarta.persistence.jdbc.user" to db.user,
                    "jakarta.persistence.jdbc.password" to db.password,
                    "hibernate.default_schema" to db.schema,
                ),
            ).use { factory ->
                factory.createEntityManager().use { manager ->
                    manager.transaction.begin()
                    try {
                        assertEquals(CommandResult.APPLIED,
                            HibernateIncidentAdapter(manager, id).activate(teamId, UUID.randomUUID(), "ROLLBACK-$id"))
                        manager.flush()
                        assertSnapshotUnchanged()
                    } finally {
                        manager.transaction.rollback()
                    }
                }
            }
            assertSnapshotUnchanged()
        }
    }
}

internal class StandDatabase(val side: String, val schema: String) {
    val url: String = System.getenv("REPLICANTO_JDBC_${side}_URL")
        ?: "jdbc:postgresql://127.0.0.1:${System.getenv("REPLICANTO_DB_${side}_PORT") ?: (55433 + (side.single() - 'A'))}/replicanto"
    val user: String = System.getenv("REPLICANTO_JDBC_USER") ?: "replicanto"
    val password: String = System.getenv("REPLICANTO_JDBC_PASSWORD") ?: "replicanto_local"
    private val snapshots = OrSetSnapshotJson.forStrings()

    fun state(): DatabaseState = connect().use { connection ->
        connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
        connection.autoCommit = false
        DatabaseState(
            connection.rows("select id, name, active_incidents from $schema.team") {
                TeamView(getObject(1, UUID::class.java), getString(2), Json.decodeFromString(getString(3)))
            },
            connection.rows("select entity_type, entity_id, field_id, snapshot from $schema.replicanto_crdt_state") {
                StoredSnapshot(getString(1), getObject(2, UUID::class.java), getString(3), snapshots.decode(getString(4)))
            },
            connection.rows("select operation_id, entity_id, command_name, command_params from $schema.replicanto_applied_operation") {
                StoredCommand(getObject(1, UUID::class.java), getObject(2, UUID::class.java), getString(3),
                    Json.parseToJsonElement(getString(4)))
            }.toSet(),
        ).also { connection.commit() }
    }

    fun identity(): String = connect().use {
        it.rows("select replica_id from $schema.replicanto_replica_identity") { getString(1) }.single()
    }

    fun clusterId(): String = connect().use {
        it.rows("select system_identifier from pg_control_system()") { getString(1) }.single()
    }

    fun version(): String = connect().use {
        it.rows("show server_version") { getString(1) }.single()
    }

    fun acknowledgements(): Map<UUID, Long> = connect().use { connection ->
        connection.rows("select team_id, revision from $schema.replicanto_sync_ack") {
            getObject(1, UUID::class.java) to getLong(2)
        }.toMap()
    }

    fun forgetReceipts() = connect().use {
        it.createStatement().use { statement -> statement.executeUpdate("update $schema.replicanto_sync_peer set received_revision = null") }
    }

    fun clean() = connect().use {
        it.createStatement().use { statement -> statement.execute("drop schema if exists $schema cascade") }
    }

    private fun connect(): Connection = DriverManager.getConnection(url, user, password)

    private fun <T> Connection.rows(query: String, read: ResultSet.() -> T): List<T> =
        createStatement().use { statement ->
            statement.executeQuery(query).use { rows ->
                buildList { while (rows.next()) add(rows.read()) }
            }
        }
}

internal data class DatabaseState(
    val teams: List<TeamView>,
    val snapshots: List<StoredSnapshot>,
    val journal: Set<StoredCommand>,
)

internal data class StoredSnapshot(
    val type: String,
    val teamId: UUID,
    val field: String,
    val state: OrSetSnapshot<String>,
)

internal data class StoredCommand(val id: UUID, val teamId: UUID, val name: String, val params: JsonElement)

internal fun json(source: String): JsonObject = Json.parseToJsonElement(source) as JsonObject

internal fun availablePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

internal fun eventually(timeout: Duration, condition: () -> Boolean) {
    val until = System.nanoTime() + timeout.toNanos()
    while (System.nanoTime() < until) {
        if (condition()) return
        Thread.sleep(40)
    }
    error("Условие не выполнено за ${timeout.toSeconds()} с.")
}
