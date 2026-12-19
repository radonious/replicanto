package io.github.radonious.replicanto.sync

import java.io.IOException
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ThreadLocalRandom

/** Настройки обмена с одним соседом. */
public data class SyncPeer @JvmOverloads constructor(
    public val id: String,
    public val transport: SyncTransport,
    public val mode: SyncMode = SyncMode.DELTA_IF_AVAILABLE,
) {
    init { requireSyncKey(id) }
}

/** Возвращает актуальные адреса локальных объектов, в том числе полученных от других реплик. */
public fun interface SyncObjectCatalog {
    public fun objects(): Collection<SyncObjectId>
}

/** Возвращает актуальный состав соседей; идентификаторы должны быть уникальны. */
public fun interface SyncPeerCatalog {
    public fun peers(): Collection<SyncPeer>
}

/** Решает, следует ли повторять неудачный обмен автоматически. */
public fun interface SyncRetryPolicy {
    public fun retry(failure: Exception): Boolean
}

/** Ошибка каталога (без адресов) или обмена с конкретным соседом. */
public data class SyncCoordinatorFailure(
    public val peerId: String?,
    public val objectId: SyncObjectId?,
    public val cause: Exception,
    public val retry: Boolean,
)

/**
 * Выполняет исходящий обмен по расписанию и по сигналу [signalChange].
 * Каталоги вызываются последовательно, транспорт разных соседей работает параллельно.
 * Для одного соседа одновременно выполняется не более одного обмена. Повторное создание
 * координатора продолжает обмен на основании подтверждений в хранилище [sync].
 * Координатор владеет своими потоками; транспортом и хранилищем владеет приложение.
 */
public class SyncCoordinator @JvmOverloads constructor(
    private val sync: PeerSync,
    private val peers: SyncPeerCatalog,
    private val objects: SyncObjectCatalog,
    interval: Duration = Duration.ofSeconds(1),
    maxConcurrentExchanges: Int = 4,
    initialRetryDelay: Duration = Duration.ofSeconds(1),
    maxRetryDelay: Duration = Duration.ofMinutes(1),
    private val jitter: Double = 0.2,
    private val retryPolicy: SyncRetryPolicy = SyncRetryPolicy { failure ->
        when (failure) {
            is HttpSyncException -> failure.statusCode in setOf(408, 425, 429) || failure.statusCode in 500..599
            else -> failure is IOException
        }
    },
    private val onFailure: (SyncCoordinatorFailure) -> Unit = {},
) : AutoCloseable {
    private val intervalNanos = positiveNanos(interval)
    private val initialRetryNanos = positiveNanos(initialRetryDelay)
    private val maxRetryNanos = positiveNanos(maxRetryDelay)
    private val parallelism = maxConcurrentExchanges

    init {
        require(parallelism > 0) { "Число параллельных обменов должно быть положительным." }
        require(initialRetryNanos <= maxRetryNanos) { "Начальная задержка больше максимальной." }
        require(jitter in 0.0..1.0) { "Доля случайного разброса должна быть от 0 до 1." }
    }

    private enum class Lifecycle { NEW, RUNNING, CLOSED }
    private val lifecycleLock = Any()
    @Volatile private var lifecycle = Lifecycle.NEW
    private val signalPending = AtomicBoolean()
    private val dispatcher = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "replicanto-sync-dispatcher-${sync.replicaId}").apply { isDaemon = true }
    }
    private val workers = Executors.newFixedThreadPool(parallelism) { task ->
        Thread(task, "replicanto-sync-worker-${sync.replicaId}").apply { isDaemon = true }
    }

    private data class Key(val peerId: String, val objectId: SyncObjectId)
    private class Entry(var peer: SyncPeer, var deadline: Long) {
        var active = true
        var running = false
        var blocked = false
        var retryDelay = 0L
        var signaled = false
    }

    // Состояние расписания принадлежит одному потоку dispatcher.
    private val entries = LinkedHashMap<Key, Entry>()
    private val busyPeers = HashSet<String>()

    /** Запускает немедленный обход и периодические проверки. Повторный запуск безопасен. */
    public fun start(): Unit = synchronized(lifecycleLock) {
        check(lifecycle != Lifecycle.CLOSED) { "Координатор уже закрыт." }
        if (lifecycle == Lifecycle.NEW) {
            lifecycle = Lifecycle.RUNNING
            dispatcher.scheduleWithFixedDelay(
                { scan() }, 0, minOf(intervalNanos, initialRetryNanos), TimeUnit.NANOSECONDS,
            )
        }
    }

    /** Ускоряет очередной обмен после фиксации изменений или обновления каталогов. */
    public fun signalChange(): Unit {
        if (lifecycle != Lifecycle.RUNNING || !signalPending.compareAndSet(false, true)) return
        execute { signalPending.set(false); scan(signaled = true) }
    }

    /** Возобновляет обмены, остановленные политикой повторов, например после исправления настроек. */
    public fun resumeBlocked(): Unit = execute {
        val now = System.nanoTime()
        entries.values.filter { it.blocked }.forEach { entry ->
            entry.blocked = false
            entry.retryDelay = 0L
            entry.deadline = now
        }
        scan(signaled = true)
    }

    /** Прекращает планирование и прерывает текущие задачи. Повторное закрытие безопасно. */
    override fun close(): Unit = synchronized(lifecycleLock) {
        lifecycle = Lifecycle.CLOSED
        dispatcher.shutdownNow()
        workers.shutdownNow()
    }

    /** Ожидает завершения потоков после [close]; вызывайте перед закрытием ресурсов приложения. */
    @Throws(InterruptedException::class)
    public fun awaitTermination(timeout: Duration): Boolean {
        check(lifecycle == Lifecycle.CLOSED) { "Сначала закройте координатор." }
        val nanos = positiveNanos(timeout)
        val started = System.nanoTime()
        if (!dispatcher.awaitTermination(nanos, TimeUnit.NANOSECONDS)) return false
        return workers.awaitTermination(maxOf(0, nanos - (System.nanoTime() - started)), TimeUnit.NANOSECONDS)
    }

    private fun scan(signaled: Boolean = false) {
        if (lifecycle != Lifecycle.RUNNING) return
        val currentPeers: List<SyncPeer>
        val currentObjects: Set<SyncObjectId>
        try {
            currentPeers = peers.peers().toList()
            require(currentPeers.map { it.id }.distinct().size == currentPeers.size) { "Повторяющийся ID соседа." }
            require(currentPeers.none { it.id == sync.replicaId }) { "Нельзя отправить снимок себе." }
            currentObjects = objects.objects().toSet()
        } catch (failure: Exception) {
            report(SyncCoordinatorFailure(null, null, failure, true))
            return
        }
        val now = System.nanoTime()
        entries.values.forEach { it.active = false }
        for (peer in currentPeers) for (objectId in currentObjects) {
            val key = Key(peer.id, objectId)
            val entry = entries.getOrPut(key) { Entry(peer, now) }
            entry.peer = peer
            entry.active = true
            if (signaled && !entry.blocked && entry.retryDelay == 0L) {
                if (entry.running) entry.signaled = true else entry.deadline = now
            }
        }
        entries.entries.removeIf { !it.value.active && !it.value.running }
        dispatch()
    }

    private fun dispatch() {
        if (lifecycle != Lifecycle.RUNNING) return
        while (busyPeers.size < parallelism) {
            val now = System.nanoTime()
            val next = entries.entries.firstOrNull { (key, entry) ->
                entry.active && !entry.running && !entry.blocked && key.peerId !in busyPeers && now - entry.deadline >= 0
            } ?: return
            val key = next.key
            val entry = next.value
            val peer = entry.peer
            // Возвращаем обработанный адрес в конец очереди, чтобы горячий объект не вытеснял другие.
            entries.remove(key)
            entries[key] = entry
            entry.running = true
            entry.signaled = false
            busyPeers.add(key.peerId)
            try {
                workers.execute {
                    val failure = try {
                        sync.exchange(peer.id, key.objectId, peer.mode, peer.transport)
                        null
                    } catch (error: Exception) { error }
                    execute { complete(key, entry, failure) }
                }
            } catch (_: RejectedExecutionException) { return }
        }
    }

    private fun complete(key: Key, entry: Entry, failure: Exception?) {
        busyPeers.remove(key.peerId)
        entry.running = false
        val now = System.nanoTime()
        when {
            !entry.active -> entries.remove(key)
            failure == null -> {
                entry.retryDelay = 0
                entry.deadline = if (entry.signaled) now else now + intervalNanos
            }
            else -> {
                val retry = try { retryPolicy.retry(failure) } catch (_: Exception) { false }
                entry.blocked = !retry
                if (retry) {
                    entry.retryDelay = if (entry.retryDelay == 0L) initialRetryNanos
                    else minOf(maxRetryNanos - entry.retryDelay, entry.retryDelay) + entry.retryDelay
                    entry.deadline = now + jittered(entry.retryDelay)
                }
                report(SyncCoordinatorFailure(key.peerId, key.objectId, failure, retry))
            }
        }
        dispatch()
    }

    private fun jittered(delay: Long): Long {
        val factor = 1 - jitter * ThreadLocalRandom.current().nextDouble()
        return maxOf(1, (delay * factor).toLong())
    }

    private fun report(failure: SyncCoordinatorFailure) {
        try { onFailure(failure) } catch (_: Exception) { /* Обработчик диагностики не останавливает обмен. */ }
    }

    private fun execute(action: () -> Unit) {
        if (lifecycle != Lifecycle.RUNNING) return
        try { dispatcher.execute(action) } catch (_: RejectedExecutionException) { /* Закрытие координатора. */ }
    }
}

private fun positiveNanos(duration: Duration): Long {
    require(duration > Duration.ZERO) { "Интервал должен быть положительным." }
    return duration.toNanos().also { require(it <= Long.MAX_VALUE / 4) { "Слишком большой интервал." } }
}
