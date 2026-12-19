package io.github.radonious.replicanto.sync

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class HttpSyncTransportTest {
    @Test
    fun resendsIdenticalPayloadWhenResponseConnectionIsLost() {
        val lostResponses = CopyOnWriteArrayList<ByteArray>()
        val route = "/peer-sync"
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext(route) { exchange ->
            exchange.use {
                val request = exchange.requestBody.readAllBytes()
                lostResponses += request
                if (lostResponses.size == 2) {
                    for (header in listOf(
                        "X-Replicanto-Sync-Protocol", "X-Replicanto-Sync-Recipient", "X-Replicanto-Sync-Revision",
                    )) {
                        exchange.responseHeaders.set(header, exchange.requestHeaders.getFirst(header))
                    }
                    exchange.sendResponseHeaders(204, -1)
                }
            }
        }
        try {
            server.start()
            HttpClient.newHttpClient().use { client ->
                val address = URI("http://127.0.0.1:${server.address.port}$route")
                val attempts = mutableListOf<Pair<Int, Boolean>>()
                val events = mutableListOf<SyncEvent>()
                val transport = HttpSyncTransport(address, client,
                    onAttempt = { bytes, delta -> attempts += bytes to delta },
                    observer = SyncObserver { events += it })
                val message = SyncRequest("источник", "сосед", SyncObjectId("notes", "заметка"), 2, 1, byteArrayOf(0, -1))
                assertEquals(SyncResponse.Accepted(2), transport.send(message))
                assertEquals(List(2) { message.payload.size to true }, attempts)
                assertEquals(2, lostResponses.size)
                assertEquals(listOf(SyncOutcome.ERROR, SyncOutcome.ACCEPTED), events.map { it.outcome })
                assertEquals(listOf(false, true), events.map { it.retry })
                assertTrue(events.all { it.stage == SyncStage.HTTP_ATTEMPT && it.payloadBytes == 2L })
                lostResponses.forEach { assertContentEquals(message.payload, it) }
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun observesPermanentHttpErrorWithoutRetry() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/peer-sync") { exchange -> exchange.use { exchange.sendResponseHeaders(403, -1) } }
        try {
            server.start()
            HttpClient.newHttpClient().use { client ->
                val events = mutableListOf<SyncEvent>()
                val transport = HttpSyncTransport(URI("http://127.0.0.1:${server.address.port}/peer-sync"), client,
                    observer = SyncObserver { events += it; throw IllegalStateException("observer") })
                val request = SyncRequest("A", "B", SyncObjectId("notes", "id"), 1, null, byteArrayOf(1))
                assertEquals(403, assertFailsWith<HttpSyncException> { transport.send(request) }.statusCode)
                assertEquals(1, events.size)
                assertEquals(SyncOutcome.ERROR, events.single().outcome)
                assertEquals(HttpSyncException::class.java.name, events.single().errorClass)
            }
        } finally {
            server.stop(0)
        }
    }

}
