package io.github.radonious.replicanto.sync

import io.github.radonious.replicanto.CrdtSnapshotJson
import io.github.radonious.replicanto.GCounter
import io.github.radonious.replicanto.GSet
import io.github.radonious.replicanto.LwwRegister
import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetSnapshotJson
import io.github.radonious.replicanto.PnCounter
import io.github.radonious.replicanto.ReplicatedText
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CrdtSyncCodecsTest {
    @Test
    fun orSetPreservesConcurrentAddition() {
        val format = OrSetSnapshotJson.forStrings()
        val left = OrSet<String>("A").apply { add("milk") }
        val starting = left.snapshot()
        val right = OrSet<String>("B").apply { merge(starting); add("apples") }
        left.remove("milk")
        val merged = assertConsistentExchange(
            CrdtSyncCodecs.orSet(String.serializer()), format::encode, format::decode,
            starting, left.snapshot(), right.snapshot(),
        )
        assertEquals(setOf("apples"), OrSet<String>("B").apply { merge(merged) }.read())
    }

    @Test
    fun growOnlySetCombinesIndependentAdditions() {
        val format = CrdtSnapshotJson.gSetForStrings()
        val left = GSet<String>().apply { add("shared") }
        val starting = left.snapshot()
        val right = GSet<String>().apply { merge(starting); add("right") }
        left.add("left")
        val merged = assertConsistentExchange(
            CrdtSyncCodecs.gSet(String.serializer()), format::encode, format::decode,
            starting, left.snapshot(), right.snapshot(),
        )
        assertEquals(setOf("shared", "left", "right"), merged.elements)
    }

    @Test
    fun orSetFallsBackToFullWhenSenderHasLostTheAcknowledgedState() {
        val format = OrSetSnapshotJson.forStrings()
        val codec = CrdtSyncCodecs.orSet(String.serializer())
        val acknowledged = OrSet<String>("A").apply { add("older") }.snapshot()
        val replacement = OrSet<String>("replacement").apply { add("newer") }.snapshot()
        assertNull(codec.deltaBetween(format.encode(acknowledged).encodeToByteArray(), format.encode(replacement).encodeToByteArray()))
    }

    @Test
    fun snapshotBytesAreIndependentOfSetOrderButKeepElementOrder() {
        val elements = ListSerializer(Int.serializer())
        val format = CrdtSnapshotJson.gSet(elements)
        val codec = CrdtSyncCodecs.gSet(elements)
        val forward = GSet<List<Int>>().apply { add(listOf(2, 1)); add(listOf(1, 2)) }.snapshot()
        val reverse = GSet<List<Int>>().apply { add(listOf(1, 2)); add(listOf(2, 1)) }.snapshot()
        val first = codec.mergeSnapshots(null, format.encode(forward).encodeToByteArray())
        val second = codec.mergeSnapshots(null, format.encode(reverse).encodeToByteArray())
        assertContentEquals(first, second)
        assertEquals(forward, format.decode(first.decodeToString()))
    }

    @Test
    fun growOnlyCounterSumsIndependentIncrements() {
        val format = CrdtSnapshotJson.gCounter()
        val left = GCounter("A").apply { increment(2) }
        val starting = left.snapshot()
        val right = GCounter("B").apply { merge(starting); increment(5) }
        left.increment(3)
        val merged = assertConsistentExchange(
            CrdtSyncCodecs.gCounter(), format::encode, format::decode, starting, left.snapshot(), right.snapshot(),
        )
        assertEquals(10L, GCounter("B").apply { merge(merged) }.read())
    }

    @Test
    fun pnCounterCombinesBothComponents() {
        val format = CrdtSnapshotJson.pnCounter()
        val left = PnCounter("A").apply { increment(9) }
        val starting = left.snapshot()
        val right = PnCounter("B").apply { merge(starting); increment(5); decrement(2) }
        left.decrement(4)
        val merged = assertConsistentExchange(
            CrdtSyncCodecs.pnCounter(), format::encode, format::decode, starting, left.snapshot(), right.snapshot(),
        )
        assertEquals(8L, PnCounter("B").apply { merge(merged) }.read())
    }

    @Test
    fun registerResolvesConcurrentWrites() {
        val format = CrdtSnapshotJson.lwwRegisterForStrings()
        val left = LwwRegister<String>("A").apply { write("initial") }
        val starting = left.snapshot()
        val right = LwwRegister<String>("B").apply { merge(starting); write("right") }
        left.write("left")
        val merged = assertConsistentExchange(
            CrdtSyncCodecs.lwwRegister(String.serializer()), format::encode, format::decode,
            starting, left.snapshot(), right.snapshot(),
        )
        assertEquals("right", merged.entry?.value)
    }

    @Test
    fun textPreservesConcurrentInsertAndRejectsAnUnseenAnchor() {
        val format = CrdtSnapshotJson.text()
        val codec = CrdtSyncCodecs.text()
        val left = ReplicatedText("A").apply { insert(0, "X") }
        val starting = left.snapshot()
        val right = ReplicatedText("B").apply { merge(starting); insert(1, "B") }
        left.insert(1, "A")
        val merged = assertConsistentExchange(codec, format::encode, format::decode, starting, left.snapshot(), right.snapshot())
        val result = ReplicatedText("B").apply { merge(merged) }.read()
        assertEquals(setOf('X', 'A', 'B'), result.toSet())
        assertEquals(3, result.length)

        val delta = assertNotNull(codec.deltaBetween(format.encode(starting).encodeToByteArray(), format.encode(left.snapshot()).encodeToByteArray()))
        val empty = format.encode(ReplicatedText("B").snapshot()).encodeToByteArray()
        assertNull(codec.mergeDelta(empty, delta))
    }

    private fun <S> assertConsistentExchange(
        codec: SyncCodec,
        encode: (S) -> String,
        decode: (String) -> S,
        base: S,
        sender: S,
        recipient: S,
    ): S {
        val incoming = encode(sender).encodeToByteArray()
        val local = encode(recipient).encodeToByteArray()
        assertEquals(sender, decode(codec.mergeSnapshots(null, incoming).decodeToString()))

        val delta = assertNotNull(codec.deltaBetween(encode(base).encodeToByteArray(), incoming))
        val expected = decode(codec.mergeSnapshots(local, incoming).decodeToString())
        val applied = assertNotNull(codec.mergeDelta(local, delta))
        assertEquals(expected, decode(applied.decodeToString()))
        assertEquals(expected, decode(assertNotNull(codec.mergeDelta(applied, delta)).decodeToString()))
        return expected
    }
}
