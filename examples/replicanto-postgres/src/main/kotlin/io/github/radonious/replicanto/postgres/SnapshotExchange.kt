package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.CrdtSnapshotJson
import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.sync.HttpSyncHandler
import io.github.radonious.replicanto.sync.HttpSyncTransport
import io.github.radonious.replicanto.sync.SyncMode
import io.github.radonious.replicanto.sync.SyncObjectId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Один цикл отправки используется и для ручного запуска, и для таймера. */
internal class SnapshotExchange(
    private val config: ReplicaConfig,
    private val database: ReplicaDatabase,
) : AutoCloseable {
    private val peerSync = if (config.legacyProtocol) null else database.createPeerSync()
    private val peerIds = mutableMapOf<URI, String>()
    private val progress = TeamSyncProgress(config)
    private val deltaCodec = CrdtSnapshotJson.orSetDeltaForStrings()
    private val lock = ReentrantLock(true)
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val client = HttpClient.newBuilder().connectTimeout(config.httpTimeout).build()
    private var automatic = config.automaticExchange
    private var linkEnabled = true
    private var sentBytes = 0L
    private var receivedBytes = 0L
    private var fullRequests = 0L
    private var deltaRequests = 0L
    private val disabledPeers = mutableSetOf<URI>()

    fun peerHandler(): HttpSyncHandler? = peerSync?.let(::HttpSyncHandler)

    fun start() {
        val millis = config.exchangeInterval.toMillis()
        timer.scheduleWithFixedDelay(::runScheduled, millis, millis, TimeUnit.MILLISECONDS)
    }

    fun metrics(): ExchangeMetrics = lock.withLock {
        ExchangeMetrics(sentBytes, receivedBytes, fullRequests, deltaRequests)
    }

    fun status(): ExchangeStatus = lock.withLock { ExchangeStatus(automatic, linkEnabled) }

    fun setAutomatic(enabled: Boolean): ExchangeStatus = lock.withLock {
        if (enabled) requirePeers()
        automatic = enabled
        ExchangeStatus(automatic, linkEnabled)
    }

    fun setLink(enabled: Boolean, peer: URI? = null): ExchangeStatus = lock.withLock {
        if (peer == null) {
            linkEnabled = enabled
        } else {
            require(peer in config.peerUrls) { "Сосед $peer не настроен." }
            if (enabled) disabledPeers.remove(peer) else disabledPeers.add(peer)
        }
        ExchangeStatus(automatic, linkEnabled)
    }

    fun run(): Int = lock.withLock { sendAll(availablePeers()) }

    fun replay(source: String): Int {
        val snapshot = TeamSnapshotJson.decode(source)
        return lock.withLock {
            deliver(availablePeers()) { peer ->
                send(peer, snapshot, source)
                1
            }
        }
    }

    private fun runScheduled(): Unit = lock.withLock {
        if (!automatic || !linkEnabled || disabledPeers.size == config.peerUrls.size) return@withLock
        try {
            sendAll(availablePeers())
        } catch (failure: ExchangeUnavailableException) {
            System.err.println("Обмен ${config.replicaId}: ${failure.message}")
        } catch (failure: Exception) {
            failure.printStackTrace(System.err)
        }
    }

    private fun sendAll(peers: List<URI>): Int {
        val teamIds = database.transaction { it.teamIds() }
        return deliver(peers) { peer ->
            for (teamId in teamIds) {
                if (peerSync != null) {
                    sendWithPeerSync(peer, teamId)
                } else if (config.deltaExchange) {
                    sendVersioned(peer, checkNotNull(progress.current(teamId)))
                } else {
                    val snapshot = database.transaction { checkNotNull(it.exportSnapshot(teamId)) }
                    send(peer, snapshot, TeamSnapshotJson.encode(snapshot))
                }
            }
            teamIds.size
        }
    }

    private fun deliver(peers: List<URI>, sendToPeer: (URI) -> Int): Int {
        var delivered = 0
        var firstFailure: ExchangeUnavailableException? = null
        for (peer in peers) {
            try {
                delivered += sendToPeer(peer)
            } catch (failure: ExchangeUnavailableException) {
                if (firstFailure == null) firstFailure = failure
            }
        }
        firstFailure?.let { throw it }
        return delivered
    }

    private fun availablePeers(): List<URI> {
        if (!linkEnabled) throw ExchangeUnavailableException("Отправка снимков выключена.")
        return requirePeers().filterNot(disabledPeers::contains).also {
            if (it.isEmpty()) throw ExchangeUnavailableException("Отправка всем соседям выключена.")
        }
    }

    private fun requirePeers(): List<URI> = config.peerUrls.ifEmpty {
        throw ExchangeUnavailableException("Адрес соседа не настроен.")
    }

    private fun sendWithPeerSync(peer: URI, teamId: java.util.UUID) {
        try {
            val peerId = peerIds.getOrPut(peer) { discoverPeer(peer) }
            check(peerId != config.replicaId) { "Идентификаторы отправителя и получателя должны различаться." }
            val mode = if (config.deltaExchange) SyncMode.DELTA_IF_AVAILABLE else SyncMode.FULL
            val transport = HttpSyncTransport(peer.resolve(PEER_SYNC_ROUTE), client, config.httpTimeout) { bytes, delta ->
                sentBytes += bytes
                if (delta) deltaRequests++ else fullRequests++
            }
            checkNotNull(peerSync).exchange(peerId, SyncObjectId("team", teamId.toString()), mode, transport)
        } catch (failure: IOException) {
            peerIds.remove(peer)
            throw ExchangeUnavailableException("Ошибка доставки команды $teamId соседу $peer: ${failure.message}", failure)
        } catch (failure: IllegalStateException) {
            peerIds.remove(peer)
            throw ExchangeUnavailableException("Ошибка обмена с $peer: ${failure.message}", failure)
        }
    }

    private fun discoverPeer(peer: URI): String {
        val request = HttpRequest.newBuilder(peer.resolve("/health")).timeout(config.httpTimeout).GET().build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != 200) throw IOException("Сосед не готов.")
        val payload = Json.parseToJsonElement(response.body()).jsonObject
        if (payload["syncProtocol"]?.jsonPrimitive?.content != "peer") {
            throw IOException("Сосед не поддерживает протокол peer.")
        }
        return payload.getValue("replicaId").jsonPrimitive.content
    }

    private fun sendVersioned(peer: URI, current: VersionedTeam) {
        val snapshot = current.snapshot
        val baseline = progress.acknowledged(peer, snapshot.teamId)
        if (baseline != null && baseline.revision <= current.revision) {
            val state = OrSet<String>(config.replicaId)
            state.merge(snapshot.activeIncidents)
            val delta = try {
                state.deltaSince(baseline.state)
            } catch (_: IllegalArgumentException) {
                null
            }
            if (delta != null) {
                val response = sendRequest(peer, snapshot, deltaCodec.encode(delta), current.revision, baseline.revision)
                when (response.statusCode()) {
                    200 -> {
                        acknowledge(peer, current, response)
                        return
                    }
                    404, 412 -> Unit
                    else -> requireDelivered(peer, snapshot, response)
                }
            }
        }
        val response = sendRequest(peer, snapshot, TeamSnapshotJson.encode(snapshot), current.revision)
        requireDelivered(peer, snapshot, response)
        acknowledge(peer, current, response)
    }

    private fun acknowledge(peer: URI, current: VersionedTeam, response: HttpResponse<ByteArray>) {
        if (response.headers().firstValue(SYNC_REVISION_HEADER).orElse(null) == current.revision.toString()) {
            progress.acknowledge(peer, current)
        }
    }

    private fun send(peer: URI, snapshot: TeamSnapshot, source: String) {
        requireDelivered(peer, snapshot, sendRequest(peer, snapshot, source))
    }

    private fun sendRequest(
        peer: URI, snapshot: TeamSnapshot, source: String, revision: Long? = null, base: Long? = null,
    ): HttpResponse<ByteArray> {
        val route = if (base == null) "snapshot" else "delta"
        val builder = HttpRequest.newBuilder(peer.resolve("/teams/${snapshot.teamId}/$route"))
            .timeout(config.httpTimeout)
            .header("Content-Type", "application/json")
            .header(REPLICA_ID_HEADER, config.replicaId.headerValue())
        revision?.let { builder.header(SYNC_REVISION_HEADER, it.toString()) }
        base?.let { builder.header(SYNC_BASE_HEADER, it.toString()) }
        val encoded = source.encodeToByteArray()
        val request = builder.PUT(HttpRequest.BodyPublishers.ofByteArray(encoded)).build()
        fun attempt(): HttpResponse<ByteArray> {
            sentBytes += encoded.size
            if (base == null) fullRequests++ else deltaRequests++
            return client.send(request, HttpResponse.BodyHandlers.ofByteArray()).also {
                receivedBytes += it.body().size
            }
        }
        return try {
            try {
                attempt()
            } catch (_: HttpTimeoutException) {
                // Тот же запрос сохраняет байты снимка при потере подтверждения.
                attempt()
            }
        } catch (failure: IOException) {
            throw ExchangeUnavailableException("Ошибка доставки снимка ${snapshot.teamId} соседу $peer: ${failure.message}", failure)
        }
    }

    private fun requireDelivered(peer: URI, snapshot: TeamSnapshot, result: HttpResponse<ByteArray>) {
        if (result.statusCode() != 200) {
            throw ExchangeUnavailableException("Сосед $peer вернул HTTP ${result.statusCode()} для снимка ${snapshot.teamId}.")
        }
    }

    override fun close() {
        timer.shutdownNow()
        timer.awaitTermination(config.httpTimeout.toMillis(), TimeUnit.MILLISECONDS)
        client.close()
    }
}

internal data class ExchangeMetrics(
    val sentBytes: Long, val receivedBytes: Long, val fullRequests: Long, val deltaRequests: Long,
)

internal data class ExchangeStatus(val automatic: Boolean, val linkEnabled: Boolean)

internal class ExchangeUnavailableException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

internal const val PEER_SYNC_ROUTE: String = "/peer-sync"
internal const val REPLICA_ID_HEADER: String = "X-Replicanto-Replica-Id"

internal fun String.headerValue(): String = URLEncoder.encode(this, Charsets.UTF_8)
