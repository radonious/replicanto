package io.github.radonious.replicanto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer

class CrdtDeltaTest {
    @Test
    fun growOnlySetExchangesOnlyUnknownElements() {
        val a = GSet<Int>().apply { add(1) }
        val base = a.snapshot()
        val b = GSet<Int>().apply { merge(base); add(2) }
        a.add(3)
        val expected = GSet<Int>().apply { merge(a.snapshot()); merge(b.snapshot()) }
        val codec = CrdtSnapshotJson.gSetDelta(Int.serializer())
        val fromA = codec.decode(codec.encode(a.deltaSince(base)))
        val fromB = codec.decode(codec.encode(b.deltaSince(base)))

        assertEquals(GSetDelta(setOf(3)), fromA)
        assertEquals(GSetDelta(setOf(2)), fromB)
        assertTrue(a.mergeDelta(fromB))
        assertTrue(b.mergeDelta(fromA))
        assertTrue(a.mergeDelta(fromB))
        assertEquals(expected.snapshot(), a.snapshot())
        assertEquals(expected.snapshot(), b.snapshot())
        val restored = GSet<Int>().apply {
            merge(base)
            mergeDelta(fromB)
            mergeDelta(fromA)
        }
        assertEquals(expected.snapshot(), restored.snapshot())
        assertTrue(a.deltaSince(expected.snapshot()).elements.isEmpty())
        assertFailsWith<IllegalArgumentException> { a.deltaSince(GSetSnapshot(setOf(4))) }
    }

    @Test
    fun growOnlyCounterMergesAbsoluteComponentsAndContinuesAfterRecovery() {
        val a = GCounter("A").apply { increment(2) }
        val base = a.snapshot()
        a.increment(3)
        val codec = CrdtSnapshotJson.gCounterDelta()
        val older = codec.decode(codec.encode(a.deltaSince(base)))
        val nextBase = a.snapshot()
        a.increment(4)
        val newer = codec.decode(codec.encode(a.deltaSince(nextBase)))
        val receiver = GCounter("B").apply { increment(6) }
        val expected = GCounter("C").apply { merge(a.snapshot()); merge(receiver.snapshot()) }

        assertEquals(GCounterDelta(mapOf("A" to 5L)), older)
        assertEquals(GCounterDelta(mapOf("A" to 9L)), newer)
        assertTrue(receiver.mergeDelta(newer))
        assertTrue(receiver.mergeDelta(older))
        assertTrue(receiver.mergeDelta(newer))
        assertEquals(expected.snapshot(), receiver.snapshot())
        assertEquals(15L, receiver.read())
        val restored = GCounter("A").apply { merge(base); mergeDelta(newer); increment(1) }
        assertEquals(mapOf("A" to 10L), restored.snapshot().components)
        assertFailsWith<IllegalArgumentException> { a.deltaSince(GCounterSnapshot(mapOf("A" to 10L))) }
    }

    @Test
    fun positiveNegativeCounterMergesIndependentComponents() {
        val a = PnCounter("A").apply { increment(12); decrement(2) }
        val base = a.snapshot()
        val b = PnCounter("B").apply { merge(base); increment(4); decrement(11) }
        a.decrement(10)
        val expected = PnCounter("C").apply { merge(a.snapshot()); merge(b.snapshot()) }
        val codec = CrdtSnapshotJson.pnCounterDelta()
        val fromA = codec.decode(codec.encode(a.deltaSince(base)))
        val fromB = codec.decode(codec.encode(b.deltaSince(base)))

        assertEquals(PnCounterDelta(GCounterDelta(emptyMap()), GCounterDelta(mapOf("A" to 12L))), fromA)
        assertEquals(PnCounterDelta(GCounterDelta(mapOf("B" to 4L)), GCounterDelta(mapOf("B" to 11L))), fromB)
        assertTrue(a.mergeDelta(fromB))
        assertTrue(b.mergeDelta(fromA))
        assertTrue(b.mergeDelta(fromA))
        assertEquals(expected.snapshot(), a.snapshot())
        assertEquals(expected.snapshot(), b.snapshot())
        assertEquals(-7L, b.read())
        val restored = PnCounter("A").apply {
            merge(base)
            mergeDelta(fromB)
            mergeDelta(fromA)
            decrement(1)
        }
        assertEquals(mapOf("A" to 13L, "B" to 11L), restored.snapshot().negative.components)
    }

    @Test
    fun invalidCounterDeltasLeaveAllComponentsUnchanged() {
        val single = GCounter("A").apply { increment(2) }
        val singleBase = single.snapshot()
        val components = mutableMapOf("B" to 3L)
        val singleDelta = GCounterDelta(components)
        components["C"] = -1L
        assertFailsWith<IllegalArgumentException> { single.mergeDelta(singleDelta) }
        assertEquals(singleBase, single.snapshot())

        val pair = PnCounter("A").apply { increment(2); decrement(1) }
        val pairBase = pair.snapshot()
        val negative = mutableMapOf("B" to 3L)
        val pairDelta = PnCounterDelta(GCounterDelta(mapOf("B" to 9L)), GCounterDelta(negative))
        negative[""] = 1L
        assertFailsWith<IllegalArgumentException> { pair.mergeDelta(pairDelta) }
        assertEquals(pairBase, pair.snapshot())
    }

    @Test
    fun registerDeltaDistinguishesNullValueFromNoWriteAndUsesVersionOrder() {
        val a = LwwRegister<String?>("A").apply { write("before") }
        val base = a.snapshot()
        val b = LwwRegister<String?>("B").apply { merge(base); write(null) }
        a.write("concurrent")
        val expected = LwwRegister<String?>("C").apply { merge(a.snapshot()); merge(b.snapshot()) }
        val codec = CrdtSnapshotJson.lwwRegisterDelta(String.serializer().nullable)
        val fromA = codec.decode(codec.encode(a.deltaSince(base)))
        val fromB = codec.decode(codec.encode(b.deltaSince(base)))

        assertEquals(LwwRegisterDelta<String?>(LwwEntry(2, "B", null)), fromB)
        assertTrue(a.mergeDelta(fromB))
        assertTrue(b.mergeDelta(fromA))
        assertTrue(a.mergeDelta(fromB))
        assertNull(a.read())
        assertEquals(expected.snapshot(), a.snapshot())
        assertEquals(expected.snapshot(), b.snapshot())
        val unchanged = codec.decode(codec.encode(a.deltaSince(expected.snapshot())))
        assertEquals(LwwRegisterDelta<String?>(), unchanged)
        assertTrue(a.mergeDelta(unchanged))
        assertEquals(expected.snapshot(), a.snapshot())

        assertFailsWith<IllegalArgumentException> { a.mergeDelta(LwwRegisterDelta(LwwEntry(2, "B", "conflict"))) }
        assertFailsWith<IllegalArgumentException> { a.deltaSince(LwwRegisterSnapshot(LwwEntry(3, "B", null))) }
        assertEquals(expected.snapshot(), a.snapshot())
        val restored = LwwRegister<String?>("A").apply {
            merge(base)
            mergeDelta(fromB)
            write("restored")
        }
        assertEquals(LwwEntry<String?>(3, "A", "restored"), restored.snapshot().entry)
    }

    @Test
    fun codecsDistinguishDeltasFromFullSnapshotsAndValidateVersion() {
        val full = CrdtSnapshotJson.gSetForStrings()
        val delta = CrdtSnapshotJson.gSetDeltaForStrings()
        assertFailsWith<IllegalArgumentException> { full.decode(delta.encode(GSetDelta(setOf("x")))) }
        assertFailsWith<IllegalArgumentException> { delta.decode(full.encode(GSetSnapshot(setOf("x")))) }
        assertFailsWith<IllegalArgumentException> {
            delta.decode("""{"format":"g-set-delta","version":2,"state":{"elements":["x"]}}""")
        }
        assertFailsWith<IllegalArgumentException> {
            CrdtSnapshotJson.gCounterDelta().decode(
                """{"format":"g-counter-delta","version":1,"state":{"components":{"A":-1}}}""",
            )
        }
    }
}
