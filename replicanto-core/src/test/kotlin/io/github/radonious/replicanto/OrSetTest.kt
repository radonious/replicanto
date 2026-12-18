package io.github.radonious.replicanto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OrSetTest {
    @Test
    fun addMakesElementVisibleWithItsTag() {
        val replica = OrSet<String>("A")

        replica.add("milk")

        assertEquals(setOf("milk"), replica.read())
        assertEquals(setOf(OrSetAddition("milk", OrSetTag("A", 1))), replica.snapshot().additions)
        assertTrue(replica.snapshot().removedTags.isEmpty())
    }

    @Test
    fun removeMarksAllObservedTagsOfTheElement() {
        val replica = OrSet<String>("A")
        replica.add("milk")
        replica.add("milk")
        replica.add("apples")
        val before = replica.snapshot()

        assertEquals(setOf("milk", "apples"), replica.read())
        replica.remove("milk")

        val after = replica.snapshot()
        assertEquals(setOf("apples"), replica.read())
        assertEquals(before.additions, after.additions)
        assertEquals(setOf(OrSetTag("A", 1), OrSetTag("A", 2)), after.removedTags)
    }

    @Test
    fun removeOfUnseenElementLeavesStateUnchanged() {
        val replica = OrSet<String>("A")
        replica.add("apples")
        val before = replica.snapshot()

        replica.remove("milk")

        assertEquals(before, replica.snapshot())
    }

    @Test
    fun concurrentReactivationSurvivesRemovalOfTheOriginalTag() {
        val a = OrSet<String>("A")
        val b = OrSet<String>("B")
        a.add("milk")
        b.merge(a.snapshot())

        a.remove("milk")
        b.add("milk")
        val afterClose = a.snapshot()
        val afterReactivation = b.snapshot()
        a.merge(afterReactivation)
        b.merge(afterClose)

        assertEquals(setOf("milk"), a.read())
        assertEquals(a.read(), b.read())
        assertEquals(a.snapshot(), b.snapshot())
        assertEquals(setOf(OrSetTag("A", 1)), a.snapshot().removedTags)
        assertTrue(OrSetAddition("milk", OrSetTag("B", 1)) in a.snapshot().additions)
    }

    @Test
    fun removalAfterObservingReactivationSurvivesOldSnapshotReplay() {
        val a = OrSet<String>("A")
        val b = OrSet<String>("B")
        a.add("milk")
        b.merge(a.snapshot())
        a.remove("milk")
        b.add("milk")
        a.merge(b.snapshot())
        val oldSnapshot = a.snapshot()
        assertEquals(setOf("milk"), a.read())

        a.remove("milk")
        b.merge(a.snapshot())
        a.merge(oldSnapshot)
        b.merge(oldSnapshot)

        assertTrue(a.read().isEmpty())
        assertTrue(b.read().isEmpty())
        assertEquals(a.snapshot(), b.snapshot())
        assertEquals(setOf(OrSetTag("A", 1), OrSetTag("B", 1)), a.snapshot().removedTags)
        assertEquals(setOf(OrSetTag("A", 1)), oldSnapshot.removedTags)
    }
}
