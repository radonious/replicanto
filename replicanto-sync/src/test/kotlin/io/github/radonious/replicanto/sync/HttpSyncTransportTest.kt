package io.github.radonious.replicanto.sync

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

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
                val transport = HttpSyncTransport(address, client) { bytes, delta -> attempts += bytes to delta }
                val message = SyncRequest("источник", "сосед", SyncObjectId("notes", "заметка"), 2, 1, byteArrayOf(0, -1))
                assertEquals(SyncResponse.Accepted(2), transport.send(message))
                assertEquals(List(2) { message.payload.size to true }, attempts)
                assertEquals(2, lostResponses.size)
                lostResponses.forEach { assertContentEquals(message.payload, it) }
            }
        } finally {
            server.stop(0)
        }
    }
}
