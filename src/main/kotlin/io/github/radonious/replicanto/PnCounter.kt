package io.github.radonious.replicanto

import kotlinx.serialization.Serializable

/** Счётчик с независимыми компонентами прибавлений и вычитаний. */
public class PnCounter(replicaId: String) {
    private val positive = GCounter(replicaId)
    private val negative = GCounter(replicaId)

    /** Прибавляет неотрицательное [amount]. */
    public fun increment(amount: Long): Unit = positive.increment(amount)

    /** Вычитает неотрицательное [amount]. */
    public fun decrement(amount: Long): Unit = negative.increment(amount)

    /**
     * Возвращает разность накопленных сумм.
     * При переполнении Long любой из двух сумм выбрасывает [ArithmeticException].
     */
    public fun read(): Long = positive.read() - negative.read()

    /** Копирует обе группы компонент. */
    public fun snapshot(): PnCounterSnapshot = PnCounterSnapshot(positive.snapshot(), negative.snapshot())

    /** Объединяет прибавления и вычитания независимо. */
    public fun merge(snapshot: PnCounterSnapshot): Unit {
        val positiveState = GCounterSnapshot(snapshot.positive.components.toMap())
        val negativeState = GCounterSnapshot(snapshot.negative.components.toMap())
        positive.merge(positiveState)
        negative.merge(negativeState)
    }
}

/** Полное состояние PN-Counter. */
@Serializable
public data class PnCounterSnapshot(public val positive: GCounterSnapshot, public val negative: GCounterSnapshot)
