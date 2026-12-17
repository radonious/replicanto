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
        mergeEntry(snapshot.entry)
    }

    /**
     * Возвращает победившую запись, если она новее записи в подтверждённом снимке [base].
     *
     * @throws IllegalArgumentException если запись в [base] новее текущей или отличается при той же версии.
     */
    public fun deltaSince(base: LwwRegisterSnapshot<E>): LwwRegisterDelta<E> {
        val known = base.entry
        val stored = current
        val order = compareEntries(stored, known)
        require(order >= 0) { "The acknowledged snapshot must be a subset of the local state." }
        return LwwRegisterDelta(if (order > 0) stored else null)
    }

    /** Сливает запись по логической версии и ID реплики и возвращает true. */
    public fun mergeDelta(delta: LwwRegisterDelta<E>): Boolean {
        mergeEntry(delta.entry)
        return true
    }

    private fun mergeEntry(incoming: LwwEntry<E>?) {
        if (compareEntries(incoming, current) > 0) current = incoming
    }

    private fun compareEntries(left: LwwEntry<E>?, right: LwwEntry<E>?): Int {
        if (left == null) return if (right == null) 0 else -1
        if (right == null) return 1
        val clockOrder = left.clock.compareTo(right.clock)
        val order = if (clockOrder == 0) left.replicaId.compareTo(right.replicaId) else clockOrder
        require(order != 0 || left == right) { "Conflicting register entries for the same version." }
        return order
    }
}

/** Полное состояние LWW-Register. Null означает, что записей ещё не было. */
@Serializable
public data class LwwRegisterSnapshot<E>(public val entry: LwwEntry<E>? = null)

/** Победившая запись LWW-Register. Null означает отсутствие изменений. */
@Serializable
public data class LwwRegisterDelta<E>(public val entry: LwwEntry<E>? = null)

/** Значение с логической версией и ID автора записи. */
@Serializable
public data class LwwEntry<E>(public val clock: Long, public val replicaId: String, public val value: E) {
    init {
        require(clock > 0 && replicaId.isNotBlank()) { "Register versions require a positive clock and replica ID." }
    }
}
