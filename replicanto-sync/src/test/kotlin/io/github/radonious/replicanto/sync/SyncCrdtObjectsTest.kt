package io.github.radonious.replicanto.sync

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.builtins.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SyncCrdtObjectsTest {
    private val serializer = String.serializer()
    private val codecs = mapOf(
        "or" to CrdtSyncCodecs.orSet(serializer),
        "gset" to CrdtSyncCodecs.gSet(serializer),
        "g" to CrdtSyncCodecs.gCounter(),
        "pn" to CrdtSyncCodecs.pnCounter(),
        "lww" to CrdtSyncCodecs.lwwRegister(serializer),
        "text" to CrdtSyncCodecs.text(),
    )
    private val ids = codecs.keys.associateWith { SyncObjectId(it, "example") }
    private val store = MemoryStore()
    private val a = PeerSync("A", store, codecs)
    private val b = PeerSync("B", MemoryStore(), codecs)

    @Test
    fun readsEmptyObjectsWithoutCreatingSnapshots() {
        assertEquals(emptySet(), a.orSet(id("or"), serializer).read())
        assertEquals(emptySet(), a.gSet(id("gset"), serializer).read())
        assertEquals(0L, a.gCounter(id("g")).read())
        assertEquals(0L, a.pnCounter(id("pn")).read())
        assertNull(a.lwwRegister(id("lww"), serializer).read())
        assertEquals("", a.text(id("text")).read())
        ids.values.forEach { assertNull(a.readLocal(it)) }
    }

    @Test
    fun exchangesAllSixTypesAcrossRestartAndFromBothReplicas() {
        a.orSet(id("or"), serializer).add("one")
        a.gSet(id("gset"), serializer).add("one")
        a.gCounter(id("g")).increment(2)
        a.pnCounter(id("pn")).increment(4)
        a.lwwRegister(id("lww"), serializer).write("one")
        a.text(id("text")).insert(0, "a😀b")
        exchangeAll(a, b, SyncResult.FULL)

        val restarted = PeerSync("A", store, codecs)
        restarted.orSet(id("or"), serializer).remove("one")
        restarted.gSet(id("gset"), serializer).add("two")
        restarted.gCounter(id("g")).increment(3)
        restarted.pnCounter(id("pn")).decrement(1)
        restarted.lwwRegister(id("lww"), serializer).write("two")
        restarted.text(id("text")).replace(1, 2, "X")
        exchangeAll(restarted, b, SyncResult.DELTA)
        assertEquals(setOf(), b.orSet(id("or"), serializer).read())
        assertEquals(setOf("one", "two"), b.gSet(id("gset"), serializer).read())
        assertEquals(5L, b.gCounter(id("g")).read())
        assertEquals(3L, b.pnCounter(id("pn")).read())
        assertEquals("two", b.lwwRegister(id("lww"), serializer).read())
        assertEquals("aXb", b.text(id("text")).read())

        b.orSet(id("or"), serializer).add("one")
        b.gSet(id("gset"), serializer).add("three")
        b.gCounter(id("g")).increment(7)
        b.pnCounter(id("pn")).decrement(2)
        b.lwwRegister(id("lww"), serializer).write("three")
        b.text(id("text")).remove(1, 2)
        b.text(id("text")).insert(2, "!")
        exchangeAll(b, restarted, SyncResult.FULL)
        assertEquals(setOf("one"), restarted.orSet(id("or"), serializer).read())
        assertEquals(setOf("one", "two", "three"), restarted.gSet(id("gset"), serializer).read())
        assertEquals(12L, restarted.gCounter(id("g")).read())
        assertEquals(1L, restarted.pnCounter(id("pn")).read())
        assertEquals("three", restarted.lwwRegister(id("lww"), serializer).read())
        assertEquals("ab!", restarted.text(id("text")).read())
    }

    @Test
    fun serializesConcurrentUpdatesOfOneCounterAndKeepsNoOpRevision() {
        val counter = a.gCounter(id("g"))
        val workers = Executors.newFixedThreadPool(4)
        try {
            val tasks = List(4) { workers.submit { repeat(100) { counter.increment(1) } } }
            tasks.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            workers.shutdownNow()
        }
        assertEquals(400L, counter.read())
        a.exchange("B", counter.id) { request ->
            assertEquals(400L, request.revision)
            b.receive(request)
        }
        counter.increment(0)
        assertFailsWith<IllegalArgumentException> { counter.increment(-1) }
        a.exchange("B", counter.id) { request ->
            assertEquals(400L, request.revision)
            b.receive(request)
        }
        assertEquals(400L, b.gCounter(counter.id).read())
    }

    @Test
    fun rejectsWrongCodecAndSerializerBeforeAccessingStore() {
        assertFailsWith<IllegalArgumentException> { a.gCounter(id("pn")) }
        assertFailsWith<IllegalArgumentException> { a.orSet(id("or"), Int.serializer()) }
        assertFailsWith<IllegalArgumentException> { a.gSet(id("or"), serializer) }
        assertFailsWith<IllegalArgumentException> { a.text(SyncObjectId("missing", "x")) }
        assertNull(a.readLocal(id("or")))
        assertNull(a.readLocal(id("pn")))
    }

    private fun id(type: String): SyncObjectId = ids.getValue(type)

    private fun exchangeAll(sender: PeerSync, receiver: PeerSync, expected: SyncResult) {
        ids.values.forEach { assertEquals(expected, sender.exchange(receiver.replicaId, it, receiver::receive)) }
    }
}
