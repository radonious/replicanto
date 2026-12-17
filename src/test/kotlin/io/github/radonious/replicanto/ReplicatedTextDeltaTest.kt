package io.github.radonious.replicanto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReplicatedTextDeltaTest {
    @Test
    fun concurrentTextDeltasConvergeWithFullSnapshots() {
        val a = ReplicatedText("A").apply { insert(0, "а🌍б") }
        val base = a.snapshot()
        val b = ReplicatedText("B").apply { merge(base); insert(1, "Y") }
        a.replace(1, 2, "X")
        val expected = ReplicatedText("C").apply { merge(a.snapshot()); merge(b.snapshot()) }
        val codec = CrdtSnapshotJson.textDelta()
        val fromA = codec.decode(codec.encode(a.deltaSince(base)))
        val fromB = codec.decode(codec.encode(b.deltaSince(base)))

        assertEquals(setOf(TextEntry(TextId(4, "A"), TextId(1, "A"), "X")), fromA.entries)
        assertEquals(setOf(TextId(2, "A")), fromA.removed)
        assertEquals(setOf(TextEntry(TextId(4, "B"), TextId(1, "A"), "Y")), fromB.entries)
        assertTrue(fromB.removed.isEmpty())
        assertTrue(a.mergeDelta(fromB))
        assertTrue(b.mergeDelta(fromA))
        assertTrue(b.mergeDelta(fromA))
        assertEquals(expected.snapshot(), a.snapshot())
        assertEquals(expected.snapshot(), b.snapshot())
        assertEquals("аYXб", b.read())
        assertEquals(ReplicatedTextDelta(emptySet(), emptySet()), b.deltaSince(expected.snapshot()))
    }

    @Test
    fun deliveryPermutationsAndRetriesPreserveDependenciesAndTombstoneAnchors() {
        val source = ReplicatedText("A").apply { insert(0, "a") }
        val base = source.snapshot()
        source.insert(1, "b")
        val anchor = source.deltaSince(base)
        val withoutChild = source.snapshot()
        source.insert(2, "c")
        val child = source.deltaSince(withoutChild)
        val withoutRemoval = source.snapshot()
        source.remove(1, 2)
        val removal = source.deltaSince(withoutRemoval)
        val deliveryOrders = listOf(
            listOf(anchor, child, removal), listOf(anchor, removal, child),
            listOf(child, anchor, removal), listOf(child, removal, anchor),
            listOf(removal, anchor, child), listOf(removal, child, anchor),
        )

        for (order in deliveryOrders) {
            val receiver = ReplicatedText("B").apply { merge(base) }
            val pending = order.filter { delta ->
                val before = receiver.snapshot()
                val accepted = receiver.mergeDelta(delta)
                if (!accepted) assertEquals(before, receiver.snapshot())
                !accepted
            }
            pending.forEach { assertTrue(receiver.mergeDelta(it)) }
            order.forEach { assertTrue(receiver.mergeDelta(it)) }
            assertEquals(source.snapshot(), receiver.snapshot())
            assertEquals("ac", receiver.read())
        }

        val restored = ReplicatedText("A").apply { merge(base) }
        assertFalse(restored.mergeDelta(child))
        assertFalse(restored.mergeDelta(removal))
        val full = CrdtSnapshotJson.text()
        restored.merge(full.decode(full.encode(source.snapshot())))
        assertTrue(restored.mergeDelta(child))
        assertTrue(restored.mergeDelta(removal))
        assertEquals(source.snapshot(), restored.snapshot())
        restored.insert(2, "d")
        assertEquals(setOf(TextId(4, "A")), (restored.snapshot().entries - source.snapshot().entries).map { it.id }.toSet())
        assertEquals("acd", restored.read())
    }

    @Test
    fun deltaCanIncludeBothAnAnchorAndAnInsertionRemovedBeforeDelivery() {
        val source = ReplicatedText("A")
        val base = source.snapshot()
        source.insert(0, "ab")
        source.remove(0, 1)
        val receiver = ReplicatedText("B")

        assertTrue(receiver.mergeDelta(source.deltaSince(base)))
        assertEquals(source.snapshot(), receiver.snapshot())
        assertEquals("b", receiver.read())
    }

    @Test
    fun missingDependenciesAndConflictsDoNotApplyAnyEntriesOrAdvanceClock() {
        val receiver = ReplicatedText("R").apply { insert(0, "a") }
        val before = receiver.snapshot()
        val local = before.entries.single()
        val unattached = TextEntry(TextId(3, "A"), TextId(2, "A"), "b")
        val independent = TextEntry(TextId(4, "A"), null, "c")
        val conflict = local.copy(symbol = "x")

        assertFalse(receiver.mergeDelta(ReplicatedTextDelta(setOf(independent, unattached), setOf(local.id))))
        assertFalse(receiver.mergeDelta(ReplicatedTextDelta(setOf(independent), setOf(unattached.id))))
        assertFailsWith<IllegalArgumentException> {
            receiver.mergeDelta(ReplicatedTextDelta(setOf(independent, local, conflict), emptySet()))
        }
        assertFailsWith<IllegalArgumentException> {
            receiver.mergeDelta(ReplicatedTextDelta(setOf(independent, conflict), emptySet()))
        }
        assertFailsWith<IllegalArgumentException> {
            receiver.deltaSince(ReplicatedTextSnapshot(setOf(unattached), emptySet()))
        }
        assertEquals(before, receiver.snapshot())
        receiver.insert(1, "d")
        assertEquals(2L, receiver.snapshot().entries.maxOf { it.id.clock })
    }
}
