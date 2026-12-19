package io.github.radonious.replicanto

import kotlinx.serialization.Serializable

/**
 * Реплицируемое множество с явными метками удаления и обменом полными снимками и дельтами.
 *
 * Приложение назначает каждой реплике логического множества уникальный [replicaId]
 * и сохраняет его между запусками. Перед первой локальной записью после
 * восстановления слейте последний сохранённый полный снимок этой реплики.
 * Слияние восстанавливает счётчик по всем её добавлениям, включая удалённые.
 * Операции над одним экземпляром выполняйте последовательно, поскольку счётчик
 * и коллекции меняются совместно. Используйте элементы со стабильными
 * результатами `equals` и `hashCode`.
 */
public class OrSet<E>(private val replicaId: String) {
    init {
        require(replicaId.isNotBlank()) { "Replica ID must not be blank." }
    }

    private val additionsByTag = mutableMapOf<OrSetTag, OrSetAddition<E>>()
    private val removedTags = mutableSetOf<OrSetTag>()
    private var counter = 0L

    /** Добавляет [element] с новой меткой при каждом вызове. */
    public fun add(element: E): Unit {
        check(counter < Long.MAX_VALUE) { "This replica has exhausted its addition tags." }
        counter += 1
        val tag = OrSetTag(replicaId, counter)
        additionsByTag[tag] = OrSetAddition(element, tag)
    }

    /**
     * Помечает удалёнными все известные на этой реплике добавления [element].
     * Добавление того же элемента на другой реплике сохраняется, если его метка ещё не получена.
     */
    public fun remove(element: E): Unit {
        for ((tag, addition) in additionsByTag) {
            if (addition.element == element) {
                removedTags.add(tag)
            }
        }
    }

    /** Возвращает множество элементов, у которых осталась хотя бы одна активная метка. */
    public fun read(): Set<E> = buildSet {
        for ((tag, addition) in additionsByTag) {
            if (tag !in removedTags) {
                add(addition.element)
            }
        }
    }

    /** Копирует все добавления и метки удаления на момент вызова. */
    public fun snapshot(): OrSetSnapshot<E> = OrSetSnapshot(additionsByTag.values.toSet(), removedTags.toSet())

    /**
     * Объединяет состояние реплики с полным снимком того же логического множества.
     * Повторная доставка снимка сохраняет уже объединённое состояние.
     *
     * @throws IllegalArgumentException если снимок неполон или метка соответствует разным добавлениям.
     */
    public fun merge(snapshot: OrSetSnapshot<E>): Unit {
        mergeAdditions(snapshot.indexAdditionsByTag(), snapshot.removedTags)
    }

    /** Возвращает изменения относительно полного снимка, подтверждённого получателем. */
    public fun deltaSince(base: OrSetSnapshot<E>): OrSetDelta<E> {
        val known = base.indexAdditionsByTag()
        require(known.all { (tag, entry) -> additionsByTag[tag] == entry } && removedTags.containsAll(base.removedTags)) {
            "The acknowledged snapshot must be a subset of the local state."
        }
        return OrSetDelta(
            additionsByTag.filterKeys { it !in known }.values.toSet(),
            removedTags - base.removedTags,
        )
    }

    /**
     * Сливает дельту. Возвращает false без изменений, если для удаления не хватает добавления.
     * В этом случае отправителю следует повторить обмен полным снимком.
     */
    public fun mergeDelta(delta: OrSetDelta<E>): Boolean {
        val incoming = delta.additions.associateBy { it.tag }
        require(incoming.size == delta.additions.size) { "Each tag must identify one addition." }
        val removals = delta.removedTags.toSet()
        if (removals.any { it !in incoming && it !in additionsByTag }) return false
        mergeAdditions(incoming, removals)
        return true
    }

    private fun mergeAdditions(incomingAdditions: Map<OrSetTag, OrSetAddition<E>>, removals: Set<OrSetTag>) {
        var mergedCounter = counter
        for ((tag, addition) in incomingAdditions) {
            val existing = additionsByTag[tag]
            require(existing == null || existing == addition) { "Conflicting additions for tag $tag." }
            if (tag.replicaId == replicaId) {
                mergedCounter = maxOf(mergedCounter, tag.counter)
            }
        }

        additionsByTag.putAll(incomingAdditions)
        removedTags.addAll(removals)
        counter = mergedCounter
    }
}

/** Полное состояние OR-Set, включая добавления, метки которых уже удалены. */
public data class OrSetSnapshot<E>(
    public val additions: Set<OrSetAddition<E>>,
    public val removedTags: Set<OrSetTag>,
)

/** Новые добавления и метки удаления OR-Set относительно подтверждённого состояния. */
@Serializable
public data class OrSetDelta<E>(
    public val additions: Set<OrSetAddition<E>>,
    public val removedTags: Set<OrSetTag>,
)

/** Отдельное добавление элемента с его уникальной меткой. */
@Serializable
public data class OrSetAddition<E>(public val element: E, public val tag: OrSetTag)

/** Метка добавления из идентификатора реплики и её локального номера операции. */
@Serializable
public data class OrSetTag(public val replicaId: String, public val counter: Long) {
    init {
        require(replicaId.isNotBlank()) { "Replica ID must not be blank." }
        require(counter > 0) { "Addition counter must be positive." }
    }
}

internal fun <E> OrSetSnapshot<E>.indexAdditionsByTag(): Map<OrSetTag, OrSetAddition<E>> {
    val indexed = additions.associateBy { it.tag }
    require(indexed.size == additions.size) { "Each tag must identify one addition." }
    require(indexed.keys.containsAll(removedTags)) {
        "A full snapshot must include the addition for every removed tag."
    }
    return indexed
}
