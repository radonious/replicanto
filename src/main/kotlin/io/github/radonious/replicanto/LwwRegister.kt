package io.github.radonious.replicanto

import kotlinx.serialization.Serializable

/**
 * Регистр выбирает запись по логической версии, затем по ID реплики.
 * Используйте уникальный ID на каждую пишущую реплику. После перезапуска под прежним
 * ID восстановите снимок перед записью. Если реплика видела чужую версию, следующая
 * запись получит больший номер.
 */
public class LwwRegister<E>(private val replicaId: String) {
    private var current: LwwEntry<E>? = null

    init {
        require(replicaId.isNotBlank()) { "Replica ID must not be blank." }
    }

    /** Записывает значение с новой логической версией. */
    public fun write(value: E): Unit {
        val clock = current?.clock ?: 0L
        check(clock < Long.MAX_VALUE) { "Register clock is exhausted." }
        current = LwwEntry(clock + 1, replicaId, value)
    }

    /** Возвращает текущее значение или null для пустого регистра. */
    public fun read(): E? = current?.value

    /** Возвращает победившую запись, включая её версию. */
    public fun snapshot(): LwwRegisterSnapshot<E> = LwwRegisterSnapshot(current)

    /** Сохраняет запись с максимальной парой «логическая версия, ID реплики». */
    public fun merge(snapshot: LwwRegisterSnapshot<E>): Unit {
        val incoming = snapshot.entry ?: return
        val stored = current
        if (stored == null) {
            current = incoming
            return
        }
        val clockOrder = incoming.clock.compareTo(stored.clock)
        val order = if (clockOrder == 0) incoming.replicaId.compareTo(stored.replicaId) else clockOrder
        require(order != 0 || incoming == stored) { "Conflicting register entries for the same version." }
        if (order > 0) current = incoming
    }
}

/** Полное состояние LWW-Register. Null означает, что записей ещё не было. */
@Serializable
public data class LwwRegisterSnapshot<E>(public val entry: LwwEntry<E>? = null)

/** Значение с логической версией и ID автора записи. */
@Serializable
public data class LwwEntry<E>(public val clock: Long, public val replicaId: String, public val value: E) {
    init {
        require(clock > 0 && replicaId.isNotBlank()) { "Register versions require a positive clock and replica ID." }
    }
}
