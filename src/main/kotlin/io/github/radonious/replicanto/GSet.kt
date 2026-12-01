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
}

/** Полное состояние G-Set. */
@Serializable
public data class GSetSnapshot<E>(public val elements: Set<E>)
