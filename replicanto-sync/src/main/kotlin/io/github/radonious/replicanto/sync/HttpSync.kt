package io.github.radonious.replicanto.sync

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpHandler
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.time.Duration
import java.util.Base64

/** HTTP-маршрут вернул код ошибки вместо ответа протокола. */
public class HttpSyncException(public val statusCode: Int) :
    IOException("HTTP-маршрут синхронизации вернул статус $statusCode.")

/**
 * Отправляет сообщения на один HTTP(S)-маршрут соседа.
 * [client] создаёт и закрывает приложение. [onAttempt] получает размер тела и признак дельты
 * перед каждой попыткой, включая повтор после ошибки ввода-вывода. [observer] получает
 * событие об исходе каждой попытки после её завершения.
 */
public class HttpSyncTransport(
    private val endpoint: URI,
    private val client: HttpClient,
    private val timeout: Duration = Duration.ofSeconds(5),
    private val onAttempt: (payloadBytes: Int, delta: Boolean) -> Unit = { _, _ -> },
    private val observer: SyncObserver,
) : SyncTransport {
    @JvmOverloads
    public constructor(endpoint: URI, client: HttpClient, timeout: Duration = Duration.ofSeconds(5),
        onAttempt: (payloadBytes: Int, delta: Boolean) -> Unit = { _, _ -> }) :
        this(endpoint, client, timeout, onAttempt, SyncObserver.NONE)

    init {
        require(endpoint.scheme in setOf("http", "https") && endpoint.host != null &&
            endpoint.userInfo == null && endpoint.rawFragment == null && endpoint.rawQuery == null) {
            "Требуется HTTP(S)-адрес маршрута синхронизации."
        }
        require(timeout > Duration.ZERO) { "Тайм-аут должен быть положительным." }
    }

    override fun send(request: SyncRequest): SyncResponse {
        val message = HttpRequest.newBuilder(endpoint)
            .timeout(timeout)
            .header(PROTOCOL, VERSION)
            .header("Content-Type", MEDIA_TYPE)
            .header(SENDER, encode(request.senderId))
            .header(RECIPIENT, encode(request.recipientId))
            .header(OBJECT_TYPE, encode(request.objectId.type))
            .header(OBJECT_ID, encode(request.objectId.id))
            .header(REVISION, request.revision.toString())
        request.baseRevision?.let { message.header(BASE, it.toString()) }
        val httpRequest = message.PUT(HttpRequest.BodyPublishers.ofByteArray(request.payload.copyOf())).build()
        fun attempt(retry: Boolean): SyncResponse {
            val startedAt = System.nanoTime()
            fun report(outcome: SyncOutcome, failure: Exception? = null) {
                observer.report(request.senderId, request.recipientId, request.objectId, SyncStage.HTTP_ATTEMPT,
                    request.format(), outcome, request.payload.size.toLong(), startedAt, retry, failure = failure)
            }
            val response = try {
                onAttempt(request.payload.size, request.baseRevision != null)
                deliver(httpRequest)
            } catch (failure: Exception) {
                report(SyncOutcome.ERROR, failure)
                if (failure is IOException && !retry) return attempt(true)
                throw failure
            }
            val outcome = try {
                validateResponse(request, response)
            } catch (failure: Exception) {
                report(SyncOutcome.ERROR, failure)
                throw failure
            }
            report(outcome.outcome())
            return outcome
        }
        return attempt(false)
    }

    private fun validateResponse(request: SyncRequest, response: HttpResponse<Void>): SyncResponse {
        if (response.statusCode() != 204 && response.statusCode() != 412) {
            throw HttpSyncException(response.statusCode())
        }
        if (response.headers().allValues(PROTOCOL) != listOf(VERSION) ||
            response.headers().allValues(RECIPIENT) != listOf(encode(request.recipientId))) {
            throw IOException("Ответ маршрута синхронизации содержит неверную версию протокола или ID получателя.")
        }
        if (response.statusCode() == 412) return SyncResponse.NeedSnapshot
        val confirmed = response.headers().allValues(REVISION).singleOrNull()?.toLongOrNull()
        if (confirmed != request.revision) throw IOException("Получатель не подтвердил ревизию ${request.revision}.")
        return SyncResponse.Accepted(confirmed)
    }

    private fun deliver(request: HttpRequest): HttpResponse<Void> =
        client.send(request, HttpResponse.BodyHandlers.discarding())
}

/**
 * Обслуживает контекст JDK HttpServer. Ограничение [maxRequestBytes] применяется к снимкам и дельтам.
 * [authorize] может сопоставить ID отправителя с аутентифицированным участником или списком соседей.
 */
public class HttpSyncHandler @JvmOverloads constructor(
    private val sync: PeerSync,
    private val maxRequestBytes: Int = 4 * 1024 * 1024,
    private val authorize: (HttpExchange, String, SyncObjectId) -> Boolean = { _, _, _ -> true },
) : HttpHandler {
    init {
        require(maxRequestBytes in 1 until Int.MAX_VALUE) { "Задайте допустимый максимальный размер сообщения." }
    }

    override fun handle(exchange: HttpExchange): Unit = exchange.use {
        try {
            when {
                exchange.requestURI.path != exchange.httpContext.path || exchange.requestURI.rawQuery != null ->
                    exchange.respond(404)
                exchange.requestMethod != "PUT" -> {
                    exchange.responseHeaders.set("Allow", "PUT")
                    exchange.respond(405)
                }
                else -> receive(exchange)
            }
        } catch (_: IOException) {
            // Следующая доставка безопасна и после фиксации, если клиент не получил ответ.
        }
    }

    private fun receive(exchange: HttpExchange) {
        try {
            require(exchange.header(PROTOCOL) == VERSION && exchange.header("Content-Type") == MEDIA_TYPE)
            val sender = decode(exchange.header(SENDER))
            val recipient = decode(exchange.header(RECIPIENT))
            val objectId = SyncObjectId(decode(exchange.header(OBJECT_TYPE)), decode(exchange.header(OBJECT_ID)))
            requireSyncKey(sender)
            require(recipient == sync.replicaId)
            if (!authorize(exchange, sender, objectId)) {
                exchange.respond(403)
                return
            }
            val revision = requireNotNull(exchange.header(REVISION).toLongOrNull())
            val base = exchange.requestHeaders[BASE]?.let { requireNotNull(exchange.header(BASE).toLongOrNull()) }
            val payload = exchange.requestBody.readNBytes(maxRequestBytes + 1)
            if (payload.size > maxRequestBytes) {
                exchange.respond(413)
                return
            }
            val result = sync.receive(SyncRequest(sender, recipient, objectId, revision, base, payload))
            exchange.responseHeaders.set(PROTOCOL, VERSION)
            exchange.responseHeaders.set(RECIPIENT, encode(sync.replicaId))
            when (result) {
                is SyncResponse.Accepted -> {
                    exchange.responseHeaders.set(REVISION, result.revision.toString())
                    exchange.respond(204)
                }
                SyncResponse.NeedSnapshot -> exchange.respond(412)
            }
        } catch (_: IllegalArgumentException) {
            exchange.respond(400)
        } catch (_: CharacterCodingException) {
            exchange.respond(400)
        } catch (failure: IOException) {
            throw failure
        } catch (failure: Exception) {
            LOGGER.log(System.Logger.Level.ERROR, "Ошибка при приёме состояния Replicanto.", failure)
            exchange.respond(500)
        }
    }
}

private fun HttpExchange.header(name: String): String =
    requireNotNull(requestHeaders[name]?.singleOrNull())

private fun HttpExchange.respond(status: Int) = sendResponseHeaders(status, -1)

private fun encode(value: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(value.encodeToByteArray())

private fun decode(value: String): String {
    require(value.length in 1..342)
    return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Base64.getUrlDecoder().decode(value))).toString()
}

private val LOGGER = System.getLogger(HttpSyncHandler::class.java.name)
private const val PROTOCOL = "X-Replicanto-Sync-Protocol"
private const val VERSION = "1"
private const val SENDER = "X-Replicanto-Sync-Sender"
private const val RECIPIENT = "X-Replicanto-Sync-Recipient"
private const val OBJECT_TYPE = "X-Replicanto-Sync-Object-Type"
private const val OBJECT_ID = "X-Replicanto-Sync-Object-Id"
private const val REVISION = "X-Replicanto-Sync-Revision"
private const val BASE = "X-Replicanto-Sync-Base"
private const val MEDIA_TYPE = "application/octet-stream"
