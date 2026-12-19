package io.github.radonious.replicanto.sync

import java.io.IOException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.builtins.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import io.github.radonious.replicanto.GSet
import io.github.radonious.replicanto.CrdtSnapshotJson

class SyncCoordinatorTest {
    private val first = SyncObjectId("set", "first")
    private val second = SyncObjectId("set", "second")
    private val codecs = mapOf("set" to CrdtSyncCodecs.gSet(String.serializer()))
    private val json = CrdtSnapshotJson.gSet(String.serializer())
    private val store = CoordinatorStore()
    private val sender = PeerSync("A", store, codecs)
    private val receiver = PeerSync("B", CoordinatorStore(), codecs)

    @Test
    fun discoversNewObjectsAndPeersAndUsesSignalsAfterCommit() {
        val third = PeerSync("C", CoordinatorStore(), codecs)
        val objects = AtomicReference(listOf(first))
        val peers = AtomicReference(listOf(SyncPeer("B", receiver::receive)))
        val initial = CountDownLatch(1)
        val newObject = CountDownLatch(1)
        val newPeer = CountDownLatch(1)
        peers.set(listOf(SyncPeer("B", SyncTransport { request ->
            receiver.receive(request).also { if (request.objectId == first) initial.countDown() else newObject.countDown() }
        })))
        sender.add(first, "one")
        SyncCoordinator(sender, SyncPeerCatalog(peers::get), SyncObjectCatalog(objects::get),
            interval = Duration.ofDays(1)).use { coordinator ->
            assertEquals(emptySet(), receiver.values(first))
            coordinator.start()
            coordinator.start()
            await(initial)
            sender.add(second, "two")
            objects.set(listOf(first, second))
            peers.set(peers.get() + SyncPeer("C", SyncTransport { request ->
                third.receive(request).also { if (request.objectId == second) newPeer.countDown() }
            }))
            coordinator.signalChange()
            await(newObject)
            await(newPeer)
            assertEquals(setOf("two"), receiver.values(second))
            assertEquals(setOf("two"), third.values(second))
        }
    }

    @Test
    fun retriesLostAcknowledgementAndRestartsUsingConfirmedBase() {
        sender.add(first, "one")
        val requests = CopyOnWriteArrayList<SyncRequest>()
        val confirmed = CountDownLatch(1)
        val lost = AtomicBoolean(false)
        val transport = SyncTransport { request ->
            requests += request
            val response = receiver.receive(request)
            if (lost.compareAndSet(false, true)) throw IOException("Потеря подтверждения")
            confirmed.countDown()
            response
        }
        coordinator(sender, listOf(SyncPeer("B", transport))).use {
            it.start()
            await(confirmed)
            eventually { store.acknowledged("A", first, "B") == 1L }
        }
        assertTrue(requests.size >= 2)
        assertEquals(requests[0].revision, requests[1].revision)
        assertEquals(setOf("one"), receiver.values(first))
        val restarted = PeerSync("A", store, codecs)
        restarted.add(first, "two")
        val delta = CountDownLatch(1)
        val observed = AtomicReference<SyncRequest>()
        coordinator(restarted, listOf(SyncPeer("B", SyncTransport { request ->
            observed.compareAndSet(null, request)
            receiver.receive(request).also { delta.countDown() }
        }))).use { it.start(); await(delta) }
        assertEquals(1L, observed.get().baseRevision)
        assertEquals(setOf("one", "two"), receiver.values(first))
    }

    @Test
    fun healthyPeerContinuesWhileAnotherIsUnavailableAndWritesDuringFlightAreDelivered() {
        sender.add(first, "one")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val inFlight = AtomicInteger()
        val overlap = AtomicBoolean(false)
        val failing = SyncPeer("offline", SyncTransport {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            throw IOException("Нет связи")
        })
        val healthy = SyncPeer("B", SyncTransport { request ->
            if (inFlight.incrementAndGet() != 1) overlap.set(true)
            try {
                if (request.revision == 1L) sender.add(first, "two")
                receiver.receive(request).also { if (request.revision == 2L) delivered.countDown() }
            } finally { inFlight.decrementAndGet() }
        })
        try {
            coordinator(sender, listOf(failing, healthy)).use {
                it.start()
                await(entered)
                await(delivered)
                assertEquals(setOf("one", "two"), receiver.values(first))
                assertFalse(overlap.get())
            }
        } finally { release.countDown() }
    }

    @Test
    fun periodicallyProbesUnchangedStateAndFallsBackAfterPeerLosesState() {
        sender.add(first, "one")
        val actual = AtomicReference(receiver)
        val recovered = CountDownLatch(1)
        val requests = CopyOnWriteArrayList<SyncRequest>()
        val transport = SyncTransport { request ->
            requests += request
            actual.get().receive(request).also {
                if (actual.get() !== receiver && it is SyncResponse.Accepted) recovered.countDown()
            }
        }
        coordinator(sender, listOf(SyncPeer("B", transport))).use {
            it.start()
            eventually { store.acknowledged("A", first, "B") == 1L }
            val lostState = PeerSync("B", CoordinatorStore(), codecs)
            actual.set(lostState)
            await(recovered)
            assertEquals(setOf("one"), lostState.values(first))
            assertTrue(requests.any { it.baseRevision != null })
            assertTrue(requests.count { it.baseRevision == null } >= 2)
        }
    }

    @Test
    fun blocksPermanentFailuresUntilResumedAndInterruptsTransportOnClose() {
        sender.add(first, "one")
        val errorReported = CountDownLatch(1)
        val calls = AtomicInteger()
        val resumed = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val transport = SyncTransport { request ->
            if (calls.incrementAndGet() == 1) error("Неверная конфигурация")
            resumed.countDown()
            try { CountDownLatch(1).await() } catch (failure: InterruptedException) { interrupted.countDown(); throw failure }
            receiver.receive(request)
        }
        val coordinator = coordinator(sender, listOf(SyncPeer("B", transport))) { failure ->
            if (!failure.retry) errorReported.countDown()
        }
        coordinator.use {
            it.start()
            await(errorReported)
            it.signalChange()
            assertFalse(resumed.await(150, TimeUnit.MILLISECONDS))
            it.resumeBlocked()
            await(resumed)
        }
        await(interrupted)
        coordinator.close()
        assertFailsWith<IllegalStateException> { coordinator.start() }
    }

    @Test
    fun retriesTransientHttpStatusAndBlocksUnauthorizedPeer() {
        sender.add(first, "one")
        val unauthorizedCalls = AtomicInteger()
        val transientCalls = AtomicInteger()
        val unauthorizedReported = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val peers = listOf(
            SyncPeer("unauthorized", SyncTransport {
                unauthorizedCalls.incrementAndGet()
                throw HttpSyncException(401)
            }),
            SyncPeer("B", SyncTransport { request ->
                if (transientCalls.incrementAndGet() == 1) throw HttpSyncException(503)
                receiver.receive(request).also { delivered.countDown() }
            }),
        )
        coordinator(sender, peers) { failure ->
            if (failure.peerId == "unauthorized" && !failure.retry) unauthorizedReported.countDown()
        }.use { coordinator ->
            coordinator.start()
            await(unauthorizedReported)
            await(delivered)
            assertEquals(1, unauthorizedCalls.get())
            assertTrue(transientCalls.get() >= 2)
            assertEquals(setOf("one"), receiver.values(first))
        }
    }

    @Test
    fun limitsConcurrentExchangesAndDispatchesNextPeerAfterCompletion() {
        sender.add(first, "one")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val peers = listOf(SyncPeer("slow", SyncTransport { request ->
            entered.countDown()
            await(release)
            SyncResponse.Accepted(request.revision)
        }), SyncPeer("B", SyncTransport { request ->
            receiver.receive(request).also { delivered.countDown() }
        }))
        try {
            SyncCoordinator(sender, SyncPeerCatalog { peers }, SyncObjectCatalog { listOf(first) },
                maxConcurrentExchanges = 1).use { coordinator ->
                coordinator.start()
                await(entered)
                coordinator.signalChange()
                assertFalse(delivered.await(100, TimeUnit.MILLISECONDS))
                release.countDown()
                await(delivered)
            }
        } finally { release.countDown() }
    }

    @Test
    fun signalsDoNotSkipBackoffAfterTemporaryFailure() {
        sender.add(first, "one")
        val errorReported = CountDownLatch(1)
        val retried = CountDownLatch(1)
        val calls = AtomicInteger()
        val transport = SyncTransport { request ->
            if (calls.incrementAndGet() == 1) throw IOException("Временная ошибка")
            receiver.receive(request).also { retried.countDown() }
        }
        SyncCoordinator(sender, SyncPeerCatalog { listOf(SyncPeer("B", SyncTransport(transport::send))) },
            SyncObjectCatalog { listOf(first) },
            interval = Duration.ofMillis(25), initialRetryDelay = Duration.ofMillis(500), jitter = 0.0,
            onFailure = { errorReported.countDown() }).use { coordinator ->
            coordinator.start()
            await(errorReported)
            repeat(5) { coordinator.signalChange() }
            assertFalse(retried.await(100, TimeUnit.MILLISECONDS))
            await(retried)
        }
    }

    private fun coordinator(sync: PeerSync, peers: List<SyncPeer>, onFailure: (SyncCoordinatorFailure) -> Unit = {}) =
        SyncCoordinator(sync, SyncPeerCatalog { peers }, SyncObjectCatalog { listOf(first) },
            interval = Duration.ofMillis(25), maxConcurrentExchanges = 2, initialRetryDelay = Duration.ofMillis(25),
            maxRetryDelay = Duration.ofMillis(100), jitter = 0.0, onFailure = onFailure)

    private fun PeerSync.add(id: SyncObjectId, value: String) = updateLocal(id) {
        val set = GSet<String>()
        if (it != null) set.merge(json.decode(it.decodeToString()))
        set.add(value)
        json.encode(set.snapshot()).encodeToByteArray()
    }

    private fun PeerSync.values(id: SyncObjectId): Set<String> = GSet<String>().apply {
        readLocal(id)?.let { merge(json.decode(it.decodeToString())) }
    }.read()

    private fun await(latch: CountDownLatch) = assertTrue(latch.await(5, TimeUnit.SECONDS), "Истёк тайм-аут ожидания события")

    private fun eventually(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(condition())
    }
}

private class CoordinatorStore : SyncStore {
    private val entries = mutableMapOf<Pair<String, SyncObjectId>, Entry>()

    override fun <T> transaction(replicaId: String, objectId: SyncObjectId, action: (SyncObjectTransaction) -> T): T =
        synchronized(entries) {
            val key = replicaId to objectId
            val state = entries[key]?.let { Entry(it.version, it.acks.toMutableMap(), it.receipts.toMutableMap()) } ?: Entry()
            action(state).also { entries[key] = state }
        }

    fun acknowledged(replicaId: String, objectId: SyncObjectId, peer: String): Long? =
        transaction(replicaId, objectId) { it.acknowledged(peer)?.revision }

    private class Entry(var version: SyncVersion? = null, val acks: MutableMap<String, SyncVersion> = mutableMapOf(),
        val receipts: MutableMap<String, Long> = mutableMapOf()) : SyncObjectTransaction {
        override fun current(): SyncVersion? = version
        override fun writeCurrent(snapshot: ByteArray) { version = SyncVersion((version?.revision ?: 0) + 1, snapshot) }
        override fun acknowledged(peerId: String): SyncVersion? = acks[peerId]
        override fun acknowledge(peerId: String, version: SyncVersion) { acks[peerId] = version }
        override fun received(peerId: String): Long? = receipts[peerId]
        override fun recordReceipt(peerId: String, revision: Long) { receipts[peerId] = revision }
    }
}
