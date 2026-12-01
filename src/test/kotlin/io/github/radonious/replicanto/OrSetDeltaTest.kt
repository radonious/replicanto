package io.github.radonious.replicanto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OrSetDeltaTest {
    @Test
    fun aRemovalNeedsItsCausalBaseAndFullStateRecoversTheReceiver() {
        val a = OrSet<String>("A").apply { add("x") }
        val base = a.snapshot()
        a.remove("x")
        val codec = CrdtSnapshotJson.orSetDeltaForStrings()
        val message = codec.decode(codec.encode(a.deltaSince(base)))
        assertTrue(message.additions.isEmpty())
        val b = OrSet<String>("B")
        assertFalse(b.mergeDelta(message))
        assertTrue(b.snapshot().removedTags.isEmpty())
        b.merge(a.snapshot())
        assertTrue(b.mergeDelta(message))
        assertEquals(a.snapshot(), b.snapshot())
    }

    @Test
    fun deltasConvergeWithFullSnapshotsAfterConcurrentAddAndRemove() {
        val a = OrSet<String>("A").apply { add("x") }
        val base = a.snapshot()
        val b = OrSet<String>("B").apply { merge(base); add("x") }
        a.remove("x")
        val expected = OrSet<String>("C").apply { merge(a.snapshot()); merge(b.snapshot()) }
        val fromA = a.deltaSince(base)
        val fromB = b.deltaSince(base)
        assertTrue(a.mergeDelta(fromB))
        assertTrue(b.mergeDelta(fromA))
        assertTrue(b.mergeDelta(fromA))
        assertEquals(expected.snapshot(), a.snapshot())
        assertEquals(expected.snapshot(), b.snapshot())
        assertEquals(setOf("x"), b.read())
    }
}
