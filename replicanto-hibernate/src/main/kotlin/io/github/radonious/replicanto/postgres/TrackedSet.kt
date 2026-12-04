package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetDelta
import io.github.radonious.replicanto.OrSetSnapshot
import io.github.radonious.replicanto.OrSetTag

internal class TrackedSet(
    private val owner: Any, private val field: java.lang.reflect.Field, snapshot: OrSetSnapshot<String>,
) : AbstractMutableSet<String>() {
    fun belongsTo(entity: Any, member: java.lang.reflect.Field): Boolean = owner === entity && field == member
    private val values = linkedSetOf<String>()
    private var observed = emptyMap<String, List<OrSetTag>>()
    private val additions = linkedSetOf<String>()
    private val removals = linkedSetOf<OrSetTag>()
    var explicitWrite = false
    val startedEmpty: Boolean get() = observed.isEmpty()
    val hasChanges: Boolean get() = additions.isNotEmpty() || removals.isNotEmpty()

    init {
        reset(snapshot)
    }

    override val size: Int get() = values.size
    override fun contains(element: String): Boolean = values.contains(element)

    override fun add(element: String): Boolean {
        if (!values.add(element)) return false
        additions.add(element)
        return true
    }

    override fun remove(element: String): Boolean {
        if (!values.remove(element)) return false
        recordRemoval(element)
        return true
    }

    override fun iterator(): MutableIterator<String> {
        val delegate = values.iterator()
        return object : MutableIterator<String> {
            private var last: String? = null
            override fun hasNext(): Boolean = delegate.hasNext()
            override fun next(): String = delegate.next().also { last = it }
            override fun remove() {
                delegate.remove()
                recordRemoval(checkNotNull(last))
            }
        }
    }

    private fun recordRemoval(element: String) {
        additions.remove(element)
        removals.addAll(observed[element].orEmpty())
    }

    fun applyTo(crdt: OrSet<String>) {
        check(crdt.mergeDelta(OrSetDelta(emptySet(), removals.toSet()))) {
            "В сохранённом снимке отсутствует наблюдавшаяся метка."
        }
        additions.forEach(crdt::add)
    }

    fun reset(snapshot: OrSetSnapshot<String>) {
        observed = snapshot.additions.filter { it.tag !in snapshot.removedTags }
            .groupBy({ it.element }, { it.tag })
        if (values != observed.keys) {
            values.clear()
            values.addAll(observed.keys)
        }
        additions.clear()
        removals.clear()
    }
}
