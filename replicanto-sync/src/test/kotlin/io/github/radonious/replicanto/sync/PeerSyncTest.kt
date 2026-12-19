package io.github.radonious.replicanto.sync

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import java.util.concurrent.Executors

class PeerSyncTest {
    private val first = SyncObjectId("documents", "first")
    private val second = SyncObjectId("documents", "second")
    private val otherType = SyncObjectId("another-type", first.id)
    private val allCodecs = mapOf(first.type to SetCodec, otherType.type to SetCodec)
    private val senderStore = MemoryStore()
    private val sender = node("sender", senderStore)
    private val receiver = node("receiver")

    @Test
    fun usesTheExactConfirmedSnapshotAfterAnEditDuringDelivery() {
        sender.append(first, "one")
        assertEquals(SyncResult.FULL, sender.exchange(receiver.replicaId, first) { request ->
            assertNull(request.baseRevision)
            sender.append(first, "two")
            receiver.receive(request)
        })
        assertEquals(SyncResult.DELTA, sender.deliver(first) { request ->
            assertEquals(1L, request.baseRevision)
            assertEquals(2L, request.revision)
            assertEquals("one>two", request.payload.decodeToString())
        })
        assertEquals("one,two", receiver.value(first))
    }

    @Test
    fun ignoresAnOlderAcknowledgementThatArrivesAfterANewerOne() {
        sender.append(first, "one")
        sender.exchange(receiver.replicaId, first) { request ->
            val oldResponse = receiver.receive(request)
            sender.append(first, "two")
            assertEquals(SyncResult.FULL, sender.deliver(first))
            oldResponse
        }
        sender.append(first, "three")
        sender.deliver(first) { request ->
            assertEquals(2L, request.baseRevision)
            assertEquals("one,two>three", request.payload.decodeToString())
        }
    }

    @Test
    fun repeatsSafelyAfterACommitWithLostAcknowledgementAndThenContinuesFromDurableBase() {
        sender.append(first, "one")
        assertEquals(SyncResult.FULL, sender.deliver(first))
        sender.append(first, "two")
        assertFailsWith<IOException> {
            sender.deliver(first) {
                receiver.receive(it)
                throw IOException("Подтверждение потеряно.")
            }
        }
        assertEquals("one,two", receiver.value(first))
        val restarted = node(sender.replicaId, senderStore)
        assertEquals(SyncResult.DELTA, restarted.exchange(receiver.replicaId, first) {
            assertEquals(1L, it.baseRevision)
            receiver.receive(it)
        })
        restarted.append(first, "three")
        assertEquals(SyncResult.DELTA, restarted.exchange(receiver.replicaId, first) {
            assertEquals(2L, it.baseRevision)
            receiver.receive(it)
        })
        assertEquals("one,three,two", receiver.value(first))
    }

    @Test
    fun recoversFromMissingProgressAndFromACodecRequiringAFullSnapshot() {
        sender.append(first, "one")
        sender.deliver(first)
        sender.append(first, "two")
        val reset = node(receiver.replicaId)
        val modes = mutableListOf<Long?>()
        assertEquals(SyncResult.FULL, sender.exchange(reset.replicaId, first) {
            modes += it.baseRevision
            reset.receive(it)
        })
        assertEquals(listOf(1L, null), modes)
        assertEquals("one,two", reset.value(first))
        val request = SyncRequest(sender.replicaId, reset.replicaId, first, 3, 2, "unknown>three".encodeToByteArray())
        assertEquals(SyncResponse.NeedSnapshot, reset.receive(request))
        assertEquals("one,two", reset.value(first))
        assertEquals(SyncResponse.Accepted(3), reset.receive(request.copy(payload = "one>three".encodeToByteArray())))
        assertEquals("one,three,two", reset.value(first))
    }

    @Test
    fun isolatesConfirmationByReplicaPeerAndObjectTypeAndId() {
        sender.append(first, "one")
        sender.deliver(first)
        sender.append(second, "one")
        sender.append(otherType, "one")
        assertEquals(SyncResult.FULL, sender.deliver(second))
        assertEquals(SyncResult.FULL, sender.deliver(otherType))
        assertEquals(SyncResult.FULL, sender.exchange("third", first, node("third")::receive))

        val sharedStoreNode = node("other-sender", senderStore)
        assertEquals(SyncResult.NO_SNAPSHOT, sharedStoreNode.exchange(receiver.replicaId, first, receiver::receive))
        sharedStoreNode.append(first, "other")
        assertEquals(SyncResult.FULL, sharedStoreNode.exchange(receiver.replicaId, first, receiver::receive))
        assertEquals("one,other", receiver.value(first))
    }

    @Test
    fun fullModeSendsSnapshotsAndNeverUsesAnUnconfirmedRevision() {
        sender.append(first, "one")
        assertFailsWith<IllegalStateException> {
            sender.exchange(receiver.replicaId, first, { SyncResponse.Accepted(2) })
        }
        assertEquals(SyncResult.FULL, sender.deliver(first))
        sender.append(first, "two")
        assertEquals(SyncResult.FULL, sender.exchange(receiver.replicaId, first, SyncMode.FULL) {
            assertNull(it.baseRevision)
            receiver.receive(it)
        })
        assertEquals("one,two", receiver.value(first))
        assertEquals(SyncResult.DELTA, sender.deliver(first) { assertEquals(2L, it.baseRevision) })
    }

    @Test
    fun observesLogicalSendsFallbackAndCommittedReceivesWithoutDoubleCountingBytes() {
        val metrics = SyncMetrics()
        val events = mutableListOf<SyncEvent>()
        val observer = SyncObserver { events += it; metrics.onEvent(it) }
        val source = PeerSync("source", MemoryStore(), allCodecs, observer)
        val target = PeerSync("target", MemoryStore(), allCodecs, observer)
        assertEquals(SyncResult.NO_SNAPSHOT, source.exchange(target.replicaId, first, target::receive))
        source.append(first, "one")
        source.exchange(target.replicaId, first, target::receive)
        source.append(first, "two")
        source.exchange(target.replicaId, first, target::receive)
        source.append(first, "three")
        val reset = PeerSync(target.replicaId, MemoryStore(), allCodecs, observer)
        assertEquals(SyncResult.FULL, source.exchange(reset.replicaId, first, reset::receive))
        val sent = events.filter { it.stage == SyncStage.SEND }
        assertEquals(listOf(SyncFormat.FULL, SyncFormat.DELTA, SyncFormat.DELTA, SyncFormat.FULL), sent.map { it.format })
        assertEquals(listOf(SyncOutcome.ACCEPTED, SyncOutcome.ACCEPTED, SyncOutcome.NEED_SNAPSHOT,
            SyncOutcome.ACCEPTED), sent.map { it.outcome })
        assertEquals(sent.sumOf { it.payloadBytes }, events.filter { it.stage == SyncStage.RECEIVE }.sumOf { it.payloadBytes })
        val exchanges = events.filter { it.stage == SyncStage.EXCHANGE }
        assertEquals(4, exchanges.size)
        assertTrue(exchanges.last().fallback)
        assertTrue(exchanges.all { it.payloadBytes == 0L })
        assertEquals(1, metrics.snapshot().values.sumOf { it.fallbacks }.toInt())
        assertTrue(metrics.snapshot().filterKeys { it.outcome == SyncOutcome.ACCEPTED }.values.all { it.lastSuccessAt != null })
    }

    @Test
    fun observerFailureDoesNotAffectCommitAndFailuresAreRecorded() {
        val events = mutableListOf<SyncEvent>()
        val observer = SyncObserver { events += it; throw IllegalStateException("observer") }
        val source = PeerSync("source", MemoryStore(), allCodecs, observer)
        val store = MemoryStore()
        val target = PeerSync("target", store, allCodecs, SyncObserver { event ->
            assertEquals("one", store.transaction("target", first) { it.current()?.snapshot?.decodeToString() })
            observer.onEvent(event)
        })
        source.append(first, "one")
        assertEquals(SyncResult.FULL, source.exchange(target.replicaId, first, target::receive))
        assertEquals("one", target.value(first))
        assertFailsWith<IOException> { source.exchange(target.replicaId, first) { throw IOException("lost") } }
        assertEquals(listOf(SyncStage.SEND, SyncStage.EXCHANGE), events.takeLast(2).map { it.stage })
        assertTrue(events.takeLast(2).all { it.outcome == SyncOutcome.ERROR && it.errorClass == IOException::class.java.name })
        assertFailsWith<IllegalStateException> {
            source.exchange(target.replicaId, first) { SyncResponse.Accepted(it.revision + 1) }
        }
        assertTrue(events.takeLast(2).all { it.outcome == SyncOutcome.ERROR })
        val failingStore = object : SyncStore {
            override fun <T> transaction(replicaId: String, objectId: SyncObjectId, action: (SyncObjectTransaction) -> T): T {
                throw IOException("failed commit")
            }
        }
        val failed = PeerSync("target", failingStore, allCodecs, observer)
        assertFailsWith<IOException> { failed.receive(SyncRequest("source", "target", first, 1, null, byteArrayOf(1))) }
        assertEquals(SyncStage.RECEIVE, events.last().stage)
        assertEquals(SyncOutcome.ERROR, events.last().outcome)
    }

    @Test
    fun aggregatesConcurrentObservationsAndReturnsIndependentSnapshots() {
        val metrics = SyncMetrics()
        val start = java.time.Instant.now()
        val event = SyncEvent("source", "target", first, SyncStage.HTTP_ATTEMPT, SyncFormat.FULL,
            SyncOutcome.ACCEPTED, 3, 7, start, retry = true)
        Executors.newFixedThreadPool(4).use { executor ->
            val futures = (1..1000).map { executor.submit { metrics.onEvent(event.copy(objectId = SyncObjectId(first.type, it.toString()))) } }
            futures.forEach { it.get() }
        }
        val snapshot = metrics.snapshot()
        assertEquals(1, snapshot.size)
        val value = snapshot.values.single()
        assertEquals(1000L, value.count)
        assertEquals(3000L, value.payloadBytes)
        assertEquals(7000L, value.totalElapsedNanos)
        assertEquals(7L, value.maxElapsedNanos)
        assertEquals(1000L, value.retries)
        assertNotNull(value.lastSuccessAt)
        metrics.reset()
        assertEquals(emptyMap(), metrics.snapshot())
        assertEquals(1, snapshot.size)
    }

    private fun node(id: String, store: SyncStore = MemoryStore()) = PeerSync(id, store, allCodecs)

    private fun PeerSync.append(id: SyncObjectId, value: String) {
        updateLocal(id) { value.encodeToByteArray() }
    }

    private fun PeerSync.value(id: SyncObjectId): String? = readLocal(id)?.decodeToString()

    private fun PeerSync.deliver(id: SyncObjectId, validate: (SyncRequest) -> Unit = {}): SyncResult =
        exchange(receiver.replicaId, id) { request ->
            validate(request)
            receiver.receive(request)
        }
}

private object SetCodec : SyncCodec {
    override fun mergeSnapshots(current: ByteArray?, incoming: ByteArray): ByteArray =
        encode(decode(current) + decode(incoming))

    override fun deltaBetween(base: ByteArray, current: ByteArray): ByteArray? {
        val before = decode(base)
        val after = decode(current)
        if (!after.containsAll(before)) return null
        return "${base.decodeToString()}>${encode(after - before).decodeToString()}".encodeToByteArray()
    }

    override fun mergeDelta(current: ByteArray, delta: ByteArray): ByteArray? {
        val (required, added) = delta.decodeToString().split('>', limit = 2)
        val local = decode(current)
        if (!local.containsAll(decode(required.encodeToByteArray()))) return null
        return encode(local + decode(added.encodeToByteArray()))
    }

    private fun decode(payload: ByteArray?): Set<String> =
        payload?.decodeToString()?.split(',')?.filter(String::isNotEmpty)?.toSet().orEmpty()

    private fun encode(items: Set<String>): ByteArray = items.sorted().joinToString(",").encodeToByteArray()
}

internal class MemoryStore : SyncStore {
    private val objects = mutableMapOf<Pair<String, SyncObjectId>, MemoryObject>()

    override fun <T> transaction(
        replicaId: String,
        objectId: SyncObjectId,
        action: (SyncObjectTransaction) -> T,
    ): T = synchronized(objects) {
        val key = replicaId to objectId
        val working = objects[key]?.copyForWrite() ?: MemoryObject()
        action(working).also { objects[key] = working }
    }
}

private class MemoryObject(
    private var current: SyncVersion? = null,
    private val acknowledged: MutableMap<String, SyncVersion> = mutableMapOf(),
    private val received: MutableMap<String, Long> = mutableMapOf(),
) : SyncObjectTransaction {
    override fun current(): SyncVersion? = current

    override fun writeCurrent(snapshot: ByteArray) {
        current = SyncVersion((current?.revision ?: 0) + 1, snapshot)
    }

    override fun acknowledged(peerId: String): SyncVersion? = acknowledged[peerId]

    override fun acknowledge(peerId: String, version: SyncVersion) {
        acknowledged[peerId] = version
    }

    override fun received(peerId: String): Long? = received[peerId]

    override fun recordReceipt(peerId: String, revision: Long) {
        received[peerId] = revision
    }

    fun copyForWrite() = MemoryObject(current, acknowledged.toMutableMap(), received.toMutableMap())
}
