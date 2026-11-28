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

    fun start() {
        val millis = config.exchangeInterval.toMillis()
        timer.scheduleWithFixedDelay(::runScheduled, millis, millis, TimeUnit.MILLISECONDS)
    }

    fun status(): ExchangeStatus = lock.withLock { ExchangeStatus(automatic, linkEnabled) }

    fun setAutomatic(enabled: Boolean): ExchangeStatus = lock.withLock {
        if (enabled) requirePeer()
        automatic = enabled
        ExchangeStatus(automatic, linkEnabled)
    }

    fun setLink(enabled: Boolean): ExchangeStatus = lock.withLock {
        linkEnabled = enabled
        ExchangeStatus(automatic, linkEnabled)
    }

    fun run(): Int = lock.withLock {
        val peer = availablePeer()
        sendAll(peer)
    }

    fun replay(source: String) {
        val snapshot = TeamSnapshotJson.decode(source)
        lock.withLock { send(availablePeer(), snapshot, source) }
    }

    private fun runScheduled(): Unit = lock.withLock {
        if (!automatic || !linkEnabled) return@withLock
        try {
            sendAll(availablePeer())
        } catch (failure: ExchangeUnavailableException) {
            System.err.println("Обмен ${config.replicaId}: ${failure.message}")
        } catch (failure: Exception) {
            failure.printStackTrace(System.err)
        }
    }

    private fun sendAll(peer: URI): Int {
        val teamIds = database.transaction { it.teamIds() }
        for (teamId in teamIds) {
            val snapshot = database.transaction { checkNotNull(it.exportSnapshot(teamId)) }
            send(peer, snapshot, TeamSnapshotJson.encode(snapshot))
        }
        return teamIds.size
    }

    private fun availablePeer(): URI {
        if (!linkEnabled) throw ExchangeUnavailableException("Отправка снимков выключена.")
        return requirePeer()
    }

    private fun requirePeer(): URI = config.peerUrl ?: throw ExchangeUnavailableException("Адрес соседа не настроен.")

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
            throw ExchangeUnavailableException("Ошибка доставки снимка ${snapshot.teamId}: ${failure.message}", failure)
        }
        if (result.statusCode() != 200) {
            throw ExchangeUnavailableException("Сосед вернул HTTP ${result.statusCode()} для снимка ${snapshot.teamId}.")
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
