package io.github.radonious.replicanto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ReplicatedTextTest {
    @Test
    fun concurrentInsertAndDeleteConvergeAcrossThreeReplicas() {
        val codec = CrdtSnapshotJson.text()
        val a = ReplicatedText("A").apply { insert(0, "а🌍б") }
        val original = codec.encode(a.snapshot())
        val b = ReplicatedText("B").apply { merge(codec.decode(original)) }
        val c = ReplicatedText("C").apply { merge(codec.decode(original)) }
        a.insert(2, "X")
        b.insert(2, "Y")
        c.remove(1, 2)
        val snapshots = listOf(a.snapshot(), b.snapshot(), c.snapshot())
        a.merge(snapshots[1]); a.merge(snapshots[2])
        b.merge(snapshots[2]); b.merge(snapshots[0])
        c.merge(snapshots[0]); c.merge(snapshots[1])
        for (replica in listOf(a, b, c)) {
            replica.merge(codec.decode(original))
            assertEquals("аYXб", replica.read())
            assertEquals(a.snapshot(), replica.snapshot())
        }
    }

    @Test
    fun restoresBeforeWritingAndRejectsAnIncompleteSnapshotAtomically() {
        val a = ReplicatedText("A").apply { insert(0, "ab"); remove(0, 1) }
        val previous = a.snapshot()
        val restored = ReplicatedText("A").apply { merge(previous); insert(0, "🌍") }
        a.merge(restored.snapshot())
        assertEquals("🌍b", a.read())
        assertEquals(3L, a.snapshot().entries.maxOf { it.id.clock })
        val before = a.snapshot()
        val broken = ReplicatedTextSnapshot(setOf(TextEntry(TextId(2, "Z"), TextId(1, "Z"), "x")), emptySet())
        assertFailsWith<IllegalArgumentException> { a.merge(broken) }
        assertEquals(before, a.snapshot())
    }
}
