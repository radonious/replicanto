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

    /**
     * Возвращает изменившиеся компоненты прибавлений и вычитаний относительно снимка [base].
     *
     * @throws IllegalArgumentException если [base] содержит некорректную компоненту или значение выше текущего.
     */
    public fun deltaSince(base: PnCounterSnapshot): PnCounterDelta =
        PnCounterDelta(positive.deltaSince(base.positive), negative.deltaSince(base.negative))

    /** Объединяет компоненты прибавлений и вычитаний независимо и возвращает true. */
    public fun mergeDelta(delta: PnCounterDelta): Boolean {
        val positiveDelta = GCounterDelta(delta.positive.components.toMap())
        val negativeDelta = GCounterDelta(delta.negative.components.toMap())
        positive.mergeDelta(positiveDelta)
        negative.mergeDelta(negativeDelta)
        return true
    }
}

/** Полное состояние PN-Counter. */
@Serializable
public data class PnCounterSnapshot(public val positive: GCounterSnapshot, public val negative: GCounterSnapshot)

/** Текущие накопленные значения изменившихся компонент PN-Counter. */
@Serializable
public data class PnCounterDelta(public val positive: GCounterDelta, public val negative: GCounterDelta)
