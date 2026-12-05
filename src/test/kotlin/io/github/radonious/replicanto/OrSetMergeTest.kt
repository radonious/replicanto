package io.github.radonious.replicanto

import kotlin.test.Test
import kotlin.test.assertEquals

class OrSetMergeTest {
    private val additions = listOf(
        OrSetAddition("milk", OrSetTag("A", 1)),
        OrSetAddition("milk", OrSetTag("B", 1)),
        OrSetAddition("I99", OrSetTag("C", 1)),
    )

    // Каждая метка может отсутствовать, быть активной или быть помеченной как удалённая.
    private val states = additions.fold(listOf(OrSetSnapshot<String>(emptySet(), emptySet()))) { states, addition ->
        states.flatMap { state ->
            val withAddition = state.copy(additions = state.additions + addition)
            listOf(state, withAddition, withAddition.copy(removedTags = state.removedTags + addition.tag))
        }
    }

    @Test
    fun mergeIsCommutative() {
        for (a in states) {
            for (b in states) {
                assertEquals(merge(a, b), merge(b, a))
            }
        }
    }

    @Test
    fun mergeIsAssociative() {
        for (a in states) {
            for (b in states) {
                val ab = merge(a, b)
                for (c in states) {
                    assertEquals(merge(ab, c), merge(a, merge(b, c)))
                }
            }
        }
    }

    @Test
    fun mergeIsIdempotent() {
        for (state in states) {
            assertEquals(state, merge(state, state))
        }
    }

    private fun merge(a: OrSetSnapshot<String>, b: OrSetSnapshot<String>): OrSetSnapshot<String> {
        val replica = OrSet<String>("reader")
        replica.merge(a)
        replica.merge(b)
        return replica.snapshot()
    }
}
