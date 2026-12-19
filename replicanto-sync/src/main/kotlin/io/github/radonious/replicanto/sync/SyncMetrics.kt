package io.github.radonious.replicanto.sync

import java.time.Instant

/** Этап наблюдения за обменом. Счётчики разных этапов учитываются независимо. */
public enum class SyncStage {
    /** Полный цикл вызова PeerSync.exchange, включая восстановление базы. */
    EXCHANGE,
    /** Логическая отправка одного сообщения через SyncTransport. */
    SEND,
    /** Обработка входящего сообщения, включая фиксацию результата. */
    RECEIVE,
    /** Одна физическая попытка HTTP-запроса. */
    HTTP_ATTEMPT,
}

/** Формат переданного состояния. */
public enum class SyncFormat { FULL, DELTA }

/** Исход наблюдаемого этапа. */
public enum class SyncOutcome { ACCEPTED, NEED_SNAPSHOT, NO_SNAPSHOT, ERROR }

/**
 * Событие завершения этапа. Размер отражает тело сообщения на данном этапе в байтах;
 * у EXCHANGE он равен нулю. Время измеряется монотонными часами.
 * При ошибке [errorClass] содержит имя класса исключения, без его сообщения и содержимого снимка.
 * [fallback] отмечает цикл обмена, в котором потребовался полный снимок вместо дельты.
 */
public data class SyncEvent(
    public val replicaId: String,
    public val peerId: String,
    public val objectId: SyncObjectId,
    public val stage: SyncStage,
    public val format: SyncFormat?,
    public val outcome: SyncOutcome,
    public val payloadBytes: Long,
    public val elapsedNanos: Long,
    public val completedAt: Instant,
    public val retry: Boolean = false,
    public val fallback: Boolean = false,
    public val errorClass: String? = null,
)

/**
 * Получает события синхронизации после завершения этапа. Может вызываться параллельно.
 * Исключение обработчика не меняет исход этапа. Обработчик должен быстро возвращать управление.
 */
public fun interface SyncObserver {
    public fun onEvent(event: SyncEvent)

    public companion object {
        /** Наблюдатель без обработки событий. */
        @JvmField
        public val NONE: SyncObserver = SyncObserver {}
    }
}

/** Измерение агрегируется по реплике, соседу, этапу, формату и исходу. */
public data class SyncMetricKey(
    public val replicaId: String,
    public val peerId: String,
    public val stage: SyncStage,
    public val format: SyncFormat?,
    public val outcome: SyncOutcome,
)

/** Накопленные показатели одной группы событий. */
public data class SyncMetricValue(
    public val count: Long,
    public val payloadBytes: Long,
    public val totalElapsedNanos: Long,
    public val maxElapsedNanos: Long,
    public val retries: Long,
    public val fallbacks: Long,
    public val lastSuccessAt: Instant?,
)

/**
 * Потокобезопасное хранилище метрик в памяти. Объекты разных типов и адресов объединяются;
 * количество групп зависит от числа соседей и этапов, а также формата и исхода.
 * Для измерения HTTP-трафика используйте группы HTTP_ATTEMPT, для логического обмена — SEND.
 */
public class SyncMetrics : SyncObserver {
    private val values = mutableMapOf<SyncMetricKey, SyncMetricValue>()

    override fun onEvent(event: SyncEvent): Unit = synchronized(values) {
        val key = SyncMetricKey(event.replicaId, event.peerId, event.stage, event.format, event.outcome)
        val previous = values[key] ?: SyncMetricValue(0, 0, 0, 0, 0, 0, null)
        values[key] = SyncMetricValue(
            previous.count + 1,
            previous.payloadBytes + event.payloadBytes,
            previous.totalElapsedNanos + event.elapsedNanos,
            maxOf(previous.maxElapsedNanos, event.elapsedNanos),
            previous.retries + if (event.retry) 1 else 0,
            previous.fallbacks + if (event.fallback) 1 else 0,
            if (event.outcome == SyncOutcome.ACCEPTED) {
                maxOf(previous.lastSuccessAt ?: event.completedAt, event.completedAt)
            } else previous.lastSuccessAt,
        )
    }

    /** Возвращает независимый снимок накопленных показателей. */
    public fun snapshot(): Map<SyncMetricKey, SyncMetricValue> = synchronized(values) { values.toMap() }

    /** Атомарно очищает накопленные показатели. */
    public fun reset(): Unit = synchronized(values) { values.clear() }
}

internal fun SyncRequest.format(): SyncFormat = if (baseRevision == null) SyncFormat.FULL else SyncFormat.DELTA

internal fun SyncResponse.outcome(): SyncOutcome = when (this) {
    is SyncResponse.Accepted -> SyncOutcome.ACCEPTED
    SyncResponse.NeedSnapshot -> SyncOutcome.NEED_SNAPSHOT
}

internal fun SyncObserver.report(
    replicaId: String,
    peerId: String,
    objectId: SyncObjectId,
    stage: SyncStage,
    format: SyncFormat?,
    outcome: SyncOutcome,
    bytes: Long,
    startedAt: Long,
    retry: Boolean = false,
    fallback: Boolean = false,
    failure: Exception? = null,
) {
    if (this === SyncObserver.NONE) return
    val event = SyncEvent(replicaId, peerId, objectId, stage, format, outcome, bytes,
        System.nanoTime() - startedAt, Instant.now(), retry, fallback, failure?.javaClass?.name)
    try {
        onEvent(event)
    } catch (_: Exception) {
        // Наблюдение не участвует в протоколе и не меняет исход обмена.
    }
}
