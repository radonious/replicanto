package io.github.radonious.replicanto.sync

/** Стабильный адрес объекта. Тип выбирает кодек, идентификатор различает объекты одного типа. */
public data class SyncObjectId(public val type: String, public val id: String) {
    init {
        requireSyncKey(type)
        requireSyncKey(id)
    }
}

/**
 * Преобразует непрозрачные для протокола снимки и дельты. Результаты слияния — полные снимки.
 * Одинаковое состояние должно иметь одинаковое двоичное представление.
 */
public interface SyncCodec {
    /** Сливает полный снимок с текущим. При первом получении текущего снимка ещё нет. */
    public fun mergeSnapshots(current: ByteArray?, incoming: ByteArray): ByteArray

    /** Строит дельту от подтверждённого снимка. Возвращает null, если нужен полный снимок. */
    public fun deltaBetween(base: ByteArray, current: ByteArray): ByteArray?

    /** Сливает дельту. Возвращает null, если для слияния недостаточно локального состояния. */
    public fun mergeDelta(current: ByteArray, delta: ByteArray): ByteArray?
}

/** Ревизия и точные байты одного полного снимка. Ревизии монотонны в пределах объекта у одной реплики. */
public data class SyncVersion(public val revision: Long, public val snapshot: ByteArray) {
    init {
        require(revision > 0) { "Ревизия должна быть положительной." }
    }
}

/** Атомарно фиксирует изменения объекта и прогресса обмена в пределах одной реплики. */
public interface SyncStore {
    /**
     * Сериализует транзакции для пары [replicaId] и [objectId], включая первый приём объекта.
     * Результат возвращается после фиксации. Исключение из [action] откатывает её изменения.
     */
    public fun <T> transaction(
        replicaId: String,
        objectId: SyncObjectId,
        action: (SyncObjectTransaction) -> T,
    ): T
}

/** Доступ к объекту и прогрессу обмена в одной транзакции. */
public interface SyncObjectTransaction {
    /** Последний локальный снимок, доступный для отправки. */
    public fun current(): SyncVersion?

    /** Сохраняет снимок с новой ревизией, строго большей всех прежних ревизий объекта. */
    public fun writeCurrent(snapshot: ByteArray)

    /** Полный локальный снимок, доставку которого подтвердил [peerId]. */
    public fun acknowledged(peerId: String): SyncVersion?

    /** Запоминает подтверждённую версию. */
    public fun acknowledge(peerId: String, version: SyncVersion)

    /** Последняя применённая ревизия отправителя [peerId]. */
    public fun received(peerId: String): Long?

    /** Запоминает доставку в той же транзакции, что и слияние. */
    public fun recordReceipt(peerId: String, revision: Long)
}

/** Сообщение от одного соседа. [baseRevision] присутствует у дельты. */
public data class SyncRequest(
    public val senderId: String,
    public val recipientId: String,
    public val objectId: SyncObjectId,
    public val revision: Long,
    public val baseRevision: Long?,
    public val payload: ByteArray,
) {
    init {
        requireSyncKey(senderId)
        requireSyncKey(recipientId)
        require(senderId != recipientId) { "Отправитель и получатель должны различаться." }
        require(revision > 0 && (baseRevision == null || baseRevision in 1..revision)) {
            "Некорректная ревизия снимка или дельты."
        }
    }
}

/** Ответ получателя на одну попытку доставки. */
public sealed interface SyncResponse {
    /** Подтверждение уже зафиксированного слияния или повторной доставки. */
    public data class Accepted(public val revision: Long) : SyncResponse

    /** У получателя отсутствует база для дельты. */
    public data object NeedSnapshot : SyncResponse
}

/** Отправляет сообщение указанному получателю и возвращает ответ. */
public fun interface SyncTransport {
    public fun send(request: SyncRequest): SyncResponse
}

/** Определяет формат исходящей доставки. */
public enum class SyncMode {
    /** Использует дельту от последнего подтверждённого снимка, если она доступна. */
    DELTA_IF_AVAILABLE,

    /** Всегда отправляет полный снимок. */
    FULL,
}

/** Итог одного цикла обмена с соседом. */
public enum class SyncResult {
    /** По этому адресу ещё нет локального снимка. */
    NO_SNAPSHOT,

    /** Сосед подтвердил полный снимок. */
    FULL,

    /** Сосед подтвердил дельту. */
    DELTA,
}

/**
 * Выбирает снимок или дельту для соседа и обрабатывает подтверждения доставки.
 * [observer] получает события отправки, завершения обмена и обработки входящих сообщений.
 */
public class PeerSync(
    public val replicaId: String,
    private val store: SyncStore,
    codecs: Map<String, SyncCodec>,
    private val observer: SyncObserver,
) {
    public constructor(replicaId: String, store: SyncStore, codecs: Map<String, SyncCodec>) :
        this(replicaId, store, codecs, SyncObserver.NONE)

    private val codecs: Map<String, SyncCodec> = codecs.toMap()

    init {
        requireSyncKey(replicaId)
        require(codecs.isNotEmpty()) { "Зарегистрируйте хотя бы один кодек синхронизации." }
        codecs.keys.forEach(::requireSyncKey)
    }

    /** Читает полный локальный снимок объекта. */
    public fun readLocal(objectId: SyncObjectId): ByteArray? {
        codec(objectId)
        return transaction(objectId) { it.current()?.snapshot?.copyOf() }
    }

    /** Атомарно применяет локальное изменение, заданное полным снимком. */
    public fun updateLocal(objectId: SyncObjectId, update: (ByteArray?) -> ByteArray) {
        val codec = codec(objectId)
        transaction(objectId) { tx ->
            val current = tx.current()?.snapshot
            val proposed = update(current?.copyOf())
            val joined = codec.mergeSnapshots(current?.copyOf(), proposed.copyOf())
            if (!joined.contentEquals(current)) tx.writeCurrent(joined)
        }
    }

    /**
     * Отправляет состояние одного объекта. При потере базы сразу повторяет доставку полным снимком.
     * Неудачную попытку можно повторить с тем же соседом. Транспорт вызывается вне транзакции.
     */
    public fun exchange(peerId: String, objectId: SyncObjectId, transport: SyncTransport): SyncResult =
        exchange(peerId, objectId, SyncMode.DELTA_IF_AVAILABLE, transport)

    /** Выполняет обмен с явным выбором [mode]. */
    public fun exchange(
        peerId: String,
        objectId: SyncObjectId,
        mode: SyncMode,
        transport: SyncTransport,
    ): SyncResult {
        val startedAt = System.nanoTime()
        var fallback = false
        var format: SyncFormat? = null
        try {
            requireSyncKey(peerId)
            require(peerId != replicaId) { "Нельзя отправить снимок себе." }
            val codec = codec(objectId)
            val outgoing = transaction(objectId) { tx ->
                val current = tx.current()?.copySnapshot() ?: return@transaction null
                val base = if (mode == SyncMode.DELTA_IF_AVAILABLE) tx.acknowledged(peerId)?.copySnapshot() else null
                current to base
            }
            val result = if (outgoing == null) SyncResult.NO_SNAPSHOT else {
                val (current, base) = outgoing
                var deliveredDelta = false
                if (base != null && base.revision <= current.revision) {
                    format = SyncFormat.DELTA
                    val delta = codec.deltaBetween(base.snapshot, current.snapshot.copyOf())
                    if (delta != null) {
                        val request = SyncRequest(replicaId, peerId, objectId, current.revision, base.revision, delta)
                        val response = send(request, transport)
                        if (response != SyncResponse.NeedSnapshot) {
                            confirm(peerId, objectId, current, response)
                            deliveredDelta = true
                        }
                    }
                    fallback = !deliveredDelta
                }
                if (deliveredDelta) SyncResult.DELTA else {
                    format = SyncFormat.FULL
                    val request = SyncRequest(replicaId, peerId, objectId, current.revision, null, current.snapshot.copyOf())
                    confirm(peerId, objectId, current, send(request, transport))
                    SyncResult.FULL
                }
            }
            val outcome = if (result == SyncResult.NO_SNAPSHOT) SyncOutcome.NO_SNAPSHOT else SyncOutcome.ACCEPTED
            observer.report(replicaId, peerId, objectId, SyncStage.EXCHANGE, format, outcome, 0, startedAt, fallback = fallback)
            return result
        } catch (failure: Exception) {
            observer.report(replicaId, peerId, objectId, SyncStage.EXCHANGE, format, SyncOutcome.ERROR, 0, startedAt,
                fallback = fallback, failure = failure)
            throw failure
        }
    }

    private fun send(request: SyncRequest, transport: SyncTransport): SyncResponse {
        val startedAt = System.nanoTime()
        val response = try {
            transport.send(request).also { response ->
                if (response is SyncResponse.Accepted) {
                    check(response.revision == request.revision) {
                        "Сосед ${request.recipientId} не подтвердил ревизию ${request.revision} объекта ${request.objectId}."
                    }
                }
            }
        } catch (failure: Exception) {
            observer.report(replicaId, request.recipientId, request.objectId, SyncStage.SEND, request.format(),
                SyncOutcome.ERROR, request.payload.size.toLong(), startedAt, failure = failure)
            throw failure
        }
        observer.report(replicaId, request.recipientId, request.objectId, SyncStage.SEND, request.format(),
            response.outcome(), request.payload.size.toLong(), startedAt)
        return response
    }

    /** Принимает сообщение и подтверждает его после фиксации состояния и записи о получении. */
    public fun receive(request: SyncRequest): SyncResponse {
        val startedAt = System.nanoTime()
        val response = try {
            applyRequest(request)
        } catch (failure: Exception) {
            observer.report(replicaId, request.senderId, request.objectId, SyncStage.RECEIVE, request.format(),
                SyncOutcome.ERROR, request.payload.size.toLong(), startedAt, failure = failure)
            throw failure
        }
        observer.report(replicaId, request.senderId, request.objectId, SyncStage.RECEIVE, request.format(),
            response.outcome(), request.payload.size.toLong(), startedAt)
        return response
    }

    private fun applyRequest(request: SyncRequest): SyncResponse {
        require(request.recipientId == replicaId) { "Сообщение адресовано другой реплике." }
        val codec = codec(request.objectId)
        return transaction(request.objectId) { tx ->
            val current = tx.current()?.snapshot
            val received = tx.received(request.senderId)
            val base = request.baseRevision
            if (base != null && (current == null || received == null || received < base)) {
                return@transaction SyncResponse.NeedSnapshot
            }
            if (current != null && received != null && received >= request.revision) {
                return@transaction SyncResponse.Accepted(request.revision)
            }
            val joined = if (base == null) {
                codec.mergeSnapshots(current?.copyOf(), request.payload.copyOf())
            } else {
                codec.mergeDelta(checkNotNull(current).copyOf(), request.payload.copyOf())
                    ?: return@transaction SyncResponse.NeedSnapshot
            }
            if (!joined.contentEquals(current)) tx.writeCurrent(joined)
            tx.recordReceipt(request.senderId, request.revision)
            SyncResponse.Accepted(request.revision)
        }
    }

    private fun confirm(peerId: String, objectId: SyncObjectId, version: SyncVersion, response: SyncResponse) {
        check(response is SyncResponse.Accepted && response.revision == version.revision) {
            "Сосед $peerId не подтвердил ревизию ${version.revision} объекта $objectId."
        }
        transaction(objectId) { tx ->
            val previous = tx.acknowledged(peerId)
            if (previous == null || previous.revision < version.revision) tx.acknowledge(peerId, version)
        }
    }

    internal fun codec(objectId: SyncObjectId): SyncCodec =
        requireNotNull(codecs[objectId.type]) { "Нет кодека для типа ${objectId.type}." }

    private fun <T> transaction(objectId: SyncObjectId, action: (SyncObjectTransaction) -> T): T =
        store.transaction(replicaId, objectId, action)
}

private fun SyncVersion.copySnapshot(): SyncVersion = copy(snapshot = snapshot.copyOf())

internal fun requireSyncKey(value: String) {
    require(value.isNotBlank() && '\u0000' !in value && Charsets.UTF_8.newEncoder().canEncode(value) &&
        value.toByteArray().size <= 256) {
        "Идентификатор синхронизации должен содержать от 1 до 256 байт UTF-8."
    }
}
