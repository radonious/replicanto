package io.github.radonious.replicanto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OrSetTest {
    @Test
    fun addMakesElementVisibleWithItsTag() {
        val replica = OrSet<String>("A")

        replica.add("I42")

        assertEquals(setOf("I42"), replica.read())
        assertEquals(setOf(OrSetAddition("I42", OrSetTag("A", 1))), replica.snapshot().additions)
        assertTrue(replica.snapshot().removedTags.isEmpty())
    }

    @Test
    fun removeMarksAllObservedTagsOfTheElement() {
        val replica = OrSet<String>("A")
        replica.add("I42")
        replica.add("I42")
        replica.add("I99")
        val before = replica.snapshot()

        assertEquals(setOf("I42", "I99"), replica.read())
        replica.remove("I42")

        val after = replica.snapshot()
        assertEquals(setOf("I99"), replica.read())
        assertEquals(before.additions, after.additions)
        assertEquals(setOf(OrSetTag("A", 1), OrSetTag("A", 2)), after.removedTags)
    }

    @Test
    fun removeOfUnseenElementLeavesStateUnchanged() {
        val replica = OrSet<String>("A")
        replica.add("I99")
        val before = replica.snapshot()

        replica.remove("I42")

        assertEquals(before, replica.snapshot())
    }

    @Test
    fun concurrentReactivationSurvivesRemovalOfTheOriginalTag() {
        val a = OrSet<String>("A")
        val b = OrSet<String>("B")
        a.add("I42")
        b.merge(a.snapshot())

        a.remove("I42")
        b.add("I42")
        val afterClose = a.snapshot()
        val afterReactivation = b.snapshot()
        a.merge(afterReactivation)
        b.merge(afterClose)

        assertEquals(setOf("I42"), a.read())
        assertEquals(a.read(), b.read())
        assertEquals(a.snapshot(), b.snapshot())
        assertEquals(setOf(OrSetTag("A", 1)), a.snapshot().removedTags)
        assertTrue(OrSetAddition("I42", OrSetTag("B", 1)) in a.snapshot().additions)
    }

    @Test
    fun removalAfterObservingReactivationSurvivesOldSnapshotReplay() {
        val a = OrSet<String>("A")
        val b = OrSet<String>("B")
        a.add("I42")
        b.merge(a.snapshot())
        a.remove("I42")
        b.add("I42")
        a.merge(b.snapshot())
        val oldSnapshot = a.snapshot()
        assertEquals(setOf("I42"), a.read())

        a.remove("I42")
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
