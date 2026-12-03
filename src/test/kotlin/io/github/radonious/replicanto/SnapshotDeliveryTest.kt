package io.github.radonious.replicanto

import kotlin.test.Test
import kotlin.test.assertEquals

class SnapshotDeliveryTest {
    @Test
    fun observedRemoveSetPreservesTheConcurrentReaddition() {
        val codec = OrSetSnapshotJson.forStrings()
        val a = OrSet<String>("A").apply { add("x") }
        val old = a.snapshot()
        val b = OrSet<String>("B").apply { merge(old); add("x") }
        val c = OrSet<String>("C").apply { merge(old); add("y") }
        a.remove("x")
        verifyDelivery(
            listOf(old, a.snapshot(), b.snapshot(), c.snapshot()), setOf("x", "y"),
            codec::encode, codec::decode, { OrSet<String>("receiver") }, OrSet<String>::merge,
            OrSet<String>::snapshot, OrSet<String>::read,
        )
    }

    @Test
    fun growOnlySetKeepsTheUnion() {
        val codec = CrdtSnapshotJson.gSetForStrings()
        val a = GSet<String>().apply { add("x") }
        val old = a.snapshot()
        a.add("a")
        val b = GSet<String>().apply { add("b") }
        val c = GSet<String>().apply { add("x"); add("c") }
        verifyDelivery(
            listOf(old, a.snapshot(), b.snapshot(), c.snapshot()), setOf("x", "a", "b", "c"),
            codec::encode, codec::decode, ::GSet, GSet<String>::merge, GSet<String>::snapshot, GSet<String>::read,
        )
    }

    @Test
    fun growOnlyCounterKeepsTheMaximumOfEachComponent() {
        val codec = CrdtSnapshotJson.gCounter()
        val a = GCounter("A").apply { increment(1) }
        val old = a.snapshot()
        a.increment(4)
        val b = GCounter("B").apply { increment(2) }
        val c = GCounter("C").apply { increment(3) }
        verifyDelivery(
            listOf(old, a.snapshot(), b.snapshot(), c.snapshot()), 10L,
            codec::encode, codec::decode, { GCounter("receiver") }, GCounter::merge, GCounter::snapshot, GCounter::read,
        )
    }

    @Test
    fun positiveNegativeCounterMergesBothMapsWithoutCountingDuplicates() {
        val codec = CrdtSnapshotJson.pnCounter()
        val a = PnCounter("A").apply { increment(2); decrement(1) }
        val old = a.snapshot()
        a.decrement(2)
        val b = PnCounter("B").apply { increment(5) }
        val c = PnCounter("C").apply { decrement(7) }
        verifyDelivery(
            listOf(old, a.snapshot(), b.snapshot(), c.snapshot()), -3L,
            codec::encode, codec::decode, { PnCounter("receiver") }, PnCounter::merge, PnCounter::snapshot, PnCounter::read,
        )
    }

    @Test
    fun registerResolvesEqualClocksInEveryDeliveryOrder() {
        val codec = CrdtSnapshotJson.lwwRegisterForStrings()
        val a = LwwRegister<String>("A").apply { write("old") }
        val old = a.snapshot()
        a.write("a")
        val b = LwwRegister<String>("B").apply { merge(old); write("b") }
        val c = LwwRegister<String>("C").apply { merge(old); write("c") }
        verifyDelivery(
            listOf(old, a.snapshot(), b.snapshot(), c.snapshot()), "c",
            codec::encode, codec::decode, { LwwRegister<String>("receiver") }, LwwRegister<String>::merge,
            LwwRegister<String>::snapshot, LwwRegister<String>::read,
        )
    }

    @Test
    fun textKeepsConcurrentInsertsAndAnObservedDeletion() {
        val codec = CrdtSnapshotJson.text()
        val a = ReplicatedText("A").apply { insert(0, "а🌍б") }
        val old = a.snapshot()
        a.insert(2, "X")
        val b = ReplicatedText("B").apply { merge(old); insert(2, "Y") }
        val c = ReplicatedText("C").apply { merge(old); remove(1, 2) }
        verifyDelivery(
            listOf(old, a.snapshot(), b.snapshot(), c.snapshot()), "аYXб",
            codec::encode, codec::decode, { ReplicatedText("receiver") }, ReplicatedText::merge,
            ReplicatedText::snapshot, ReplicatedText::read,
        )
    }

    private fun <Replica, Snapshot, Value> verifyDelivery(
        messages: List<Snapshot>,
        expectedValue: Value,
        encode: (Snapshot) -> String,
        decode: (String) -> Snapshot,
        newReplica: () -> Replica,
        merge: (Replica, Snapshot) -> Unit,
        snapshot: (Replica) -> Snapshot,
        read: (Replica) -> Value,
    ) {
        val reference = newReplica()
        messages.forEach { merge(reference, it) }
        val expectedSnapshot = snapshot(reference)
        val wireMessages = messages.map(encode)
        for (order in permutations(messages.indices.toList())) {
            val receiver = newReplica()
            val (beforeRestart, afterRestart) = order.chunked(2)
            beforeRestart.forEach {
                merge(receiver, decode(wireMessages[it]))
                merge(receiver, decode(wireMessages[it]))
            }
            val restored = newReplica()
            merge(restored, decode(encode(snapshot(receiver))))
            assertEquals(snapshot(receiver), snapshot(restored), "Восстановление для $order")
            for (index in afterRestart + beforeRestart) {
                merge(restored, decode(wireMessages[index]))
                merge(restored, decode(wireMessages[index]))
            }
            assertEquals(expectedValue, read(restored), "Видимое состояние для $order")
            assertEquals(expectedSnapshot, snapshot(restored), "Полный снимок для $order")
        }
    }

    private fun permutations(indices: List<Int>): List<List<Int>> {
        if (indices.isEmpty()) return listOf(emptyList())
        return indices.flatMap { first -> permutations(indices - first).map { rest -> listOf(first) + rest } }
    }
}
