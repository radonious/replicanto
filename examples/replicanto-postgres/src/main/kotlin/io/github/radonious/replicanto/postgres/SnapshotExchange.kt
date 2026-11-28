package io.github.radonious.replicanto.postgres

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
    private val lock = ReentrantLock(true)
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val client = HttpClient.newBuilder().connectTimeout(config.httpTimeout).build()
    private var automatic = config.automaticExchange
    private var linkEnabled = true
    private val disabledPeers = mutableSetOf<URI>()

    fun start() {
        val millis = config.exchangeInterval.toMillis()
        timer.scheduleWithFixedDelay(::runScheduled, millis, millis, TimeUnit.MILLISECONDS)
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
                val snapshot = database.transaction { checkNotNull(it.exportSnapshot(teamId)) }
                send(peer, snapshot, TeamSnapshotJson.encode(snapshot))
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

    private fun send(peer: URI, snapshot: TeamSnapshot, source: String) {
        val request = HttpRequest.newBuilder(peer.resolve("/teams/${snapshot.teamId}/snapshot"))
            .timeout(config.httpTimeout)
            .header("Content-Type", "application/json")
            .header(REPLICA_ID_HEADER, config.replicaId.headerValue())
            .PUT(HttpRequest.BodyPublishers.ofString(source))
            .build()
        val result = try {
            try {
                client.send(request, HttpResponse.BodyHandlers.discarding())
            } catch (_: HttpTimeoutException) {
                // Тот же запрос сохраняет байты снимка при потере подтверждения.
                client.send(request, HttpResponse.BodyHandlers.discarding())
            }
        } catch (failure: IOException) {
            throw ExchangeUnavailableException("Ошибка доставки снимка ${snapshot.teamId} соседу $peer: ${failure.message}", failure)
        }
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

internal data class ExchangeStatus(val automatic: Boolean, val linkEnabled: Boolean)

internal class ExchangeUnavailableException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

internal const val REPLICA_ID_HEADER: String = "X-Replicanto-Replica-Id"

internal fun String.headerValue(): String = URLEncoder.encode(this, Charsets.UTF_8)
