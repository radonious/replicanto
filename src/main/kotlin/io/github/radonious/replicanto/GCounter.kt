package io.github.radonious.replicanto

import kotlinx.serialization.Serializable

/**
 * Счётчик прибавлений. Каждой независимо пишущей реплике нужен уникальный ID.
 * После перезапуска под прежним ID слейте сохранённое состояние до первого прибавления.
 */
public class GCounter(private val replicaId: String) {
    private val components = mutableMapOf<String, Long>()

    init {
        require(replicaId.isNotBlank()) { "Replica ID must not be blank." }
    }

    /** Прибавляет неотрицательное [amount] к компоненте этой реплики. */
    public fun increment(amount: Long): Unit {
        require(amount >= 0) { "Increment must not be negative." }
        if (amount > 0) components[replicaId] = checkedCounterSum(components[replicaId] ?: 0L, amount)
    }

    /** Возвращает сумму компонент. При переполнении Long выбрасывает [ArithmeticException]. */
    public fun read(): Long = components.values.fold(0L, ::checkedCounterSum)

    /** Копирует значения всех компонент для сохранения и обмена. */
    public fun snapshot(): GCounterSnapshot = GCounterSnapshot(components.toMap())

    /** Сохраняет максимум по каждой реплике. */
    public fun merge(snapshot: GCounterSnapshot): Unit {
        mergeComponents(snapshot.components)
    }

    /**
     * Возвращает текущие значения компонент, выросших со времени подтверждённого снимка [base].
     *
     * @throws IllegalArgumentException если [base] содержит некорректную компоненту или значение выше текущего.
     */
    public fun deltaSince(base: GCounterSnapshot): GCounterDelta {
        val known = base.components.toMap()
        validateCounterComponents(known)
        require(known.all { (id, count) -> count <= (components[id] ?: 0L) }) {
            "The acknowledged snapshot must be a subset of the local state."
        }
        return GCounterDelta(components.filter { (id, count) -> count > (known[id] ?: 0L) })
    }

    /** Сохраняет максимум по каждой компоненте из дельты и возвращает true. */
    public fun mergeDelta(delta: GCounterDelta): Boolean {
        mergeComponents(delta.components)
        return true
    }

    private fun mergeComponents(source: Map<String, Long>) {
        val incoming = source.toMap()
        validateCounterComponents(incoming)
        for ((id, count) in incoming) {
            if (count > (components[id] ?: 0L)) components[id] = count
        }
    }
}

/** Полное состояние G-Counter. Ключ — ID реплики, значение — сумма её прибавлений. */
@Serializable
public data class GCounterSnapshot(public val components: Map<String, Long>) {
    init {
        validateCounterComponents(components)
    }
}

/** Текущие накопленные значения изменившихся компонент G-Counter. */
@Serializable
public data class GCounterDelta(public val components: Map<String, Long>) {
    init {
        validateCounterComponents(components)
    }
}

private fun validateCounterComponents(components: Map<String, Long>) {
    require(components.all { (id, value) -> id.isNotBlank() && value >= 0 }) {
        "Counter components require non-blank replica IDs and non-negative values."
    }
}

private fun checkedCounterSum(left: Long, right: Long): Long {
    if (left > Long.MAX_VALUE - right) throw ArithmeticException("Counter exceeds Long.MAX_VALUE.")
    return left + right
}
