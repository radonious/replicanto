package io.github.radonious.replicanto.sync

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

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
