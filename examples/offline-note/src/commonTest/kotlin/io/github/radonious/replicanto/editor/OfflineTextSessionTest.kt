package io.github.radonious.replicanto.editor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OfflineTextSessionTest {
    @Test
    fun restoresOfflineChangesBeforeExchangeAndMergesThreeClients() {
        var saved: String? = null
        val server = OfflineTextSession("server", null) {}
        val desktop = OfflineTextSession("desktop", null) {}
        val phone = OfflineTextSession("phone", null) {}
        val tablet = OfflineTextSession("tablet", null) { saved = it }
        server.insert(0, "а🌍б")
        for (client in listOf(desktop, phone, tablet)) client.receive(server.snapshot())
        desktop.remove(1, 2)
        server.receive(desktop.snapshot())
        tablet.insert(2, "X")
        phone.insert(2, "Y")
        val restarted = OfflineTextSession("tablet", saved) { saved = it }
        assertEquals("а🌍Xб", restarted.read())
        server.receive(phone.snapshot())
        server.receive(restarted.snapshot())
        for (client in listOf(desktop, phone, restarted)) {
            client.receive(server.snapshot())
            assertEquals("аXYб", client.read())
        }
    }

    @Test
    fun failedPersistenceDoesNotChangeTheVisibleSession() {
        val session = OfflineTextSession("A", null) { error("Storage unavailable") }
        assertFailsWith<IllegalStateException> { session.insert(0, "x") }
        assertEquals("", session.read())
    }
}
