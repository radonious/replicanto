package io.github.radonious.replicanto

/**
 * Реплицируемое множество с явными метками удаления и слиянием полных состояний.
 *
 * У каждой реплики одного логического множества должен быть свой [replicaId].
 * При восстановлении реплики сначала слейте её последний полный снимок.
 * Обращайтесь к одному экземпляру последовательно и используйте элементы
 * со стабильными результатами `equals` и `hashCode`.
 */
class OrSet<E>(private val replicaId: String) {
    init {
        require(replicaId.isNotBlank()) { "Replica ID must not be blank." }
    }

    private val additionsByTag = mutableMapOf<OrSetTag, OrSetAddition<E>>()
    private val removedTags = mutableSetOf<OrSetTag>()
    private var counter = 0L

    /** Добавляет [element] с новой меткой при каждом вызове. */
    fun add(element: E) {
        check(counter < Long.MAX_VALUE) { "This replica has exhausted its addition tags." }
        counter += 1
        val tag = OrSetTag(replicaId, counter)
        additionsByTag[tag] = OrSetAddition(element, tag)
    }

    /** Помечает удалёнными все известные на этой реплике добавления [element]. */
    fun remove(element: E) {
        for ((tag, addition) in additionsByTag) {
            if (addition.element == element) {
                removedTags.add(tag)
            }
        }
    }

    /** Возвращает множество элементов, у которых осталась хотя бы одна активная метка. */
    fun read(): Set<E> = buildSet {
        for ((tag, addition) in additionsByTag) {
            if (tag !in removedTags) {
                add(addition.element)
            }
        }
    }

    /** Копирует все добавления и метки удаления на момент вызова. */
    fun snapshot(): OrSetSnapshot<E> = OrSetSnapshot(additionsByTag.values.toSet(), removedTags.toSet())

    /** Объединяет состояние реплики с полным снимком того же логического множества. */
    fun merge(snapshot: OrSetSnapshot<E>) {
        val incomingAdditions = snapshot.additions.associateBy { it.tag }
        require(incomingAdditions.size == snapshot.additions.size) { "Each tag must identify one addition." }
        require(incomingAdditions.keys.containsAll(snapshot.removedTags)) {
            "A full snapshot must include the addition for every removed tag."
        }

        var mergedCounter = counter
        for ((tag, addition) in incomingAdditions) {
            val existing = additionsByTag[tag]
            require(existing == null || existing == addition) { "Conflicting additions for tag $tag." }
            if (tag.replicaId == replicaId) {
                mergedCounter = maxOf(mergedCounter, tag.counter)
            }
        }

        additionsByTag.putAll(incomingAdditions)
        removedTags.addAll(snapshot.removedTags)
        counter = mergedCounter
    }
}

/** Полное состояние OR-Set, включая добавления, метки которых уже удалены. */
data class OrSetSnapshot<E>(val additions: Set<OrSetAddition<E>>, val removedTags: Set<OrSetTag>)

/** Отдельное добавление элемента с его уникальной меткой. */
data class OrSetAddition<E>(val element: E, val tag: OrSetTag)

/** Метка добавления из идентификатора реплики и её локального номера операции. */
data class OrSetTag(val replicaId: String, val counter: Long) {
    init {
        require(replicaId.isNotBlank()) { "Replica ID must not be blank." }
        require(counter > 0) { "Addition counter must be positive." }
    }
}
