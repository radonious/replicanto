package io.github.radonious.replicanto.editor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OfflineTextSessionTest {
    @Test
    fun mergesIndependentEditsToASharedNote() {
        val original = "Взять ключи.\nЗакрыть окно."
        val server = OfflineTextSession("server", null) {}
        val anna = OfflineTextSession("anna", null) {}
        val maxim = OfflineTextSession("maxim", null) {}
        server.insert(0, original)
        anna.receive(server.snapshot())
        maxim.receive(server.snapshot())

        anna.insert(0, "Зарядить телефон.\n")
        maxim.insert(original.length, "\nВынести мусор.")

        server.receive(anna.snapshot())
        server.receive(maxim.snapshot())
        anna.receive(server.snapshot())
        maxim.receive(server.snapshot())
        val expected = "Зарядить телефон.\n$original\nВынести мусор."
        assertEquals(expected, anna.read())
        assertEquals(expected, maxim.read())
    }

    @Test
    fun savesRangeReplacementOnce() {
        val saved = mutableListOf<String>()
        val note = OfflineTextSession("A", null) { saved.add(it) }
        note.insert(0, "а🌍б")
        note.replace(1, 2, "X")
        assertEquals(2, saved.size)
        assertEquals("аXб", OfflineTextSession("A", saved.last()).read())
    }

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
