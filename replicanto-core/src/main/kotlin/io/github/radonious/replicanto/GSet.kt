package io.github.radonious.replicanto

import kotlinx.serialization.Serializable

/** Реплицируемое множество, в которое элементы можно добавлять. */
public class GSet<E> {
    private val elements = mutableSetOf<E>()

    /** Добавляет элемент. Повторное добавление сохраняет прежнее множество. */
    public fun add(element: E): Unit {
        elements.add(element)
    }

    /** Возвращает копию видимого множества. */
    public fun read(): Set<E> = elements.toSet()

    /** Копирует полное состояние для передачи или сохранения. */
    public fun snapshot(): GSetSnapshot<E> = GSetSnapshot(read())

    /** Объединяет локальное множество с входящим. */
    public fun merge(snapshot: GSetSnapshot<E>): Unit {
        elements.addAll(snapshot.elements)
    }

    /**
     * Возвращает элементы, которых ещё не было в подтверждённом снимке [base].
     *
     * @throws IllegalArgumentException если в текущем состоянии отсутствует элемент из [base].
     */
    public fun deltaSince(base: GSetSnapshot<E>): GSetDelta<E> {
        require(elements.containsAll(base.elements)) { "The acknowledged snapshot must be a subset of the local state." }
        return GSetDelta(elements - base.elements)
    }

    /** Объединяет элементы с дельтой и возвращает true. */
    public fun mergeDelta(delta: GSetDelta<E>): Boolean {
        elements.addAll(delta.elements)
        return true
    }
}

/** Полное состояние G-Set. */
@Serializable
public data class GSetSnapshot<E>(public val elements: Set<E>)

/** Элементы G-Set, добавленные с момента подтверждённого снимка. */
@Serializable
public data class GSetDelta<E>(public val elements: Set<E>)
