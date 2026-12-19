package io.github.radonious.replicanto.postgres

import com.sun.net.httpserver.HttpServer
import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.sync.HttpSyncHandler
import io.github.radonious.replicanto.sync.HttpSyncTransport
import io.github.radonious.replicanto.sync.SyncCoordinator
import io.github.radonious.replicanto.sync.SyncMetrics
import io.github.radonious.replicanto.sync.SyncMode
import io.github.radonious.replicanto.sync.SyncObjectId
import io.github.radonious.replicanto.sync.SyncPeer
import io.github.radonious.replicanto.sync.SyncTransport
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** Отдельные PostgreSQL, Hibernate и HTTP-сервер для каждого узла. Часы общие для всей цепочки. */
internal class ChainStand(private val scenario: ChainScenario, private val mode: SyncMode) : AutoCloseable {
    val metrics = SyncMetrics()
    val failures = ConcurrentLinkedQueue<String>()
    private val objectId = SyncObjectId("team", teamId.toString())
    private val client = HttpClient.newHttpClient()
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val coordinators = mutableListOf<SyncCoordinator>()
    private val databases = mutableListOf<ReplicaDatabase>()
    private val servers = mutableListOf<HttpServer>()
    private val schemas = mutableListOf<StandDatabase>()
    private val transportLock = ReentrantReadWriteLock(true)
    private var stopped = false
    @Volatile private var partitioned = scenario.partitionMs > 0

    fun prepare() {
        val storage = List(scenario.nodes) {
            StandDatabase(replicaName(it), "chain_" + UUID.randomUUID().toString().replace("-", ""))
        }
        check(storage.map { it.clusterId() }.distinct().size == scenario.nodes) {
            "Для каждой реплики нужен отдельный кластер PostgreSQL."
        }
        val replicas = storage.map { db ->
            schemas.add(db)
            val config = ReplicaConfig(db.side, "127.0.0.1", 0, db.url, db.user, db.password, db.schema,
                emptyList(), Duration.ofMillis(scenario.intervalMs.toLong()), false, Duration.ofSeconds(5),
                mode == SyncMode.DELTA_IF_AVAILABLE, false)
            val database = ReplicaDatabase(config).also(databases::add)
            val sync = database.createPeerSync(metrics)
            val server = HttpServer.create(InetSocketAddress(config.host, 0), 0).also(servers::add)
            server.executor = executor
            server.createContext(PEER_SYNC_ROUTE, HttpSyncHandler(sync))
            server.start()
            val endpoint = URI("http://127.0.0.1:${server.address.port}$PEER_SYNC_ROUTE")
            val transport = HttpSyncTransport(endpoint, client, config.httpTimeout, observer = metrics)
            sync to SyncPeer(db.side, SyncTransport { request ->
                transportLock.read {
                    check(!stopped)
                    transport.send(request)
                }
            }, mode)
        }
        val baseline = initialState(scenario.size)
        val snapshot = TeamSnapshot(teamId, TEAM_NAME, baseline.snapshot())
        databases.forEach { database -> database.transaction { it.importSnapshot(snapshot) } }
        val peers = replicas.map { it.second }
        for ((index, replica) in replicas.withIndex()) {
            val sync = replica.first
            val neighbors = listOfNotNull(peers.getOrNull(index - 1), peers.getOrNull(index + 1))
            // Подтверждения в обоих направлениях нужны до начала измерения дельт.
            for (peer in neighbors) sync.exchange(peer.id, objectId, SyncMode.FULL, peer.transport)
            val middle = scenario.nodes / 2
            val cutPeer = when (index) {
                middle - 1 -> peers[middle].id
                middle -> peers.getOrNull(middle - 1)?.id
                else -> null
            }
            coordinators += SyncCoordinator(sync,
                peers = { if (partitioned) neighbors.filterNot { it.id == cutPeer } else neighbors },
                objects = { listOf(objectId) },
                interval = Duration.ofMillis(scenario.intervalMs.toLong()),
                jitter = 0.0,
                onFailure = { failures.add("${sync.replicaId}->${it.peerId}: ${it.cause}") })
        }
        check(converged(baseline))
        metrics.reset()
    }

    fun start() = coordinators.forEach { it.start() }

    fun restore() {
        partitioned = false
        coordinators.forEach { it.signalChange() }
    }

    fun apply(write: ChainWrite) {
        val result = databases[write.node].transaction {
            if (write.add) it.activate(teamId, write.id, write.element) else it.close(teamId, write.id, write.element)
        }
        check(result == CommandResult.APPLIED)
    }

    fun converged(expected: OrSet<String>): Boolean {
        val snapshot = TeamSnapshot(teamId, TEAM_NAME, expected.snapshot())
        val view = TeamView(teamId, TEAM_NAME, expected.read())
        return databases.all { database ->
            database.transaction { it.exportSnapshot(teamId) == snapshot && it.read(teamId) == view }
        }
    }

    override fun close() {
        // Дождаться уже начатых HTTP-попыток до прерывания рабочих потоков.
        transportLock.write {
            stopped = true
            coordinators.forEach { it.close() }
        }
        val actions = buildList<() -> Unit> {
            coordinators.forEach { add { check(it.awaitTermination(Duration.ofSeconds(10))) } }
            servers.forEach { add { it.stop(0) } }
            add(executor::close)
            add(client::close)
            databases.forEach { add(it::close) }
            schemas.forEach { add(it::clean) }
        }
        val errors = actions.mapNotNull { runCatching(it).exceptionOrNull() }
        errors.firstOrNull()?.let { first ->
            errors.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }
}
