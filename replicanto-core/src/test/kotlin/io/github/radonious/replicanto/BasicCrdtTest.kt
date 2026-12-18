package io.github.radonious.replicanto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BasicCrdtTest {
    @Test
    fun growOnlySetConvergesAndTransfersThroughAnotherReplica() {
        val codec = CrdtSnapshotJson.gSetForStrings()
        val a = GSet<String>().apply { add("A") }
        val b = GSet<String>().apply { add("B"); add("B") }
        val old = a.snapshot()
        b.merge(codec.decode(codec.encode(old)))
        a.merge(b.snapshot())
        a.merge(old)
        val c = GSet<String>().apply { merge(a.snapshot()) }
        assertEquals(setOf("A", "B"), c.read())
        assertEquals(a.snapshot(), b.snapshot())
    }

    @Test
    fun growOnlyCounterMergesByReplicaAndRestoresItsLocalComponent() {
        val codec = CrdtSnapshotJson.gCounter()
        val a = GCounter("A").apply { increment(2) }
        val b = GCounter("B").apply { increment(3) }
        val old = a.snapshot()
        a.merge(b.snapshot())
        b.merge(codec.decode(codec.encode(a.snapshot())))
        b.merge(old)
        assertEquals(a.snapshot(), b.snapshot())
        assertEquals(5L, a.read())
        val restored = GCounter("A").apply { merge(a.snapshot()); increment(4) }
        b.merge(restored.snapshot())
        assertEquals(9L, b.read())
        assertFailsWith<IllegalArgumentException> { a.increment(-1) }
        val limit = GCounter("limit").apply { increment(Long.MAX_VALUE) }
        assertFailsWith<ArithmeticException> { limit.increment(1) }
        assertEquals(Long.MAX_VALUE, limit.read())
    }

    @Test
    fun positiveNegativeCounterMergesBothDirectionsAndCanBeNegative() {
        val codec = CrdtSnapshotJson.pnCounter()
        val a = PnCounter("A").apply { increment(2); decrement(4) }
        val b = PnCounter("B").apply { increment(3); decrement(6) }
        val old = b.snapshot()
        b.merge(a.snapshot())
        a.merge(codec.decode(codec.encode(b.snapshot())))
        a.merge(old)
        assertEquals(a.snapshot(), b.snapshot())
        assertEquals(-5L, a.read())
    }

    @Test
    fun registerResolvesConcurrentWritesAndOrdersWritesAfterObservation() {
        val codec = CrdtSnapshotJson.lwwRegisterForStrings()
        val a = LwwRegister<String>("A").apply { write("a") }
        val b = LwwRegister<String>("B").apply { write("b") }
        val old = a.snapshot()
        a.merge(codec.decode(codec.encode(b.snapshot())))
        b.merge(old)
        assertEquals("b", a.read())
        assertEquals(a.snapshot(), b.snapshot())
        val restored = LwwRegister<String>("A").apply { merge(a.snapshot()); write("new") }
        b.merge(restored.snapshot())
        b.merge(old)
        assertEquals("new", b.read())
        assertEquals(2L, b.snapshot().entry?.clock)
        val unknownVersion = codec.encode(restored.snapshot()).replace("\"version\":1", "\"version\":80")
        assertFailsWith<IllegalArgumentException> { codec.decode(unknownVersion) }
    }
}
