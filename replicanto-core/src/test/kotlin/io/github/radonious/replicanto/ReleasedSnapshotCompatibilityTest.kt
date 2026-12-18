package io.github.radonious.replicanto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class ReleasedSnapshotCompatibilityTest {
    // Снимки записаны кодеками тега v0.1.0 (ccc56cd).
    private val released = javaClass.getResourceAsStream("/compatibility/v0.1.0/snapshots.json")!!
        .bufferedReader(Charsets.UTF_8).use { Json.parseToJsonElement(it.readText()).jsonObject }

    @Test
    fun observedRemoveSetRestoresTagsAndContinuesWriting() {
        val codec = OrSetSnapshotJson.forStrings()
        val snapshot = codec.decode(source("or-set"))
        val restored = OrSet<String>("A").apply { merge(snapshot) }
        assertEquals(setOf("kept"), restored.read())
        assertEquals(setOf(OrSetTag("A", 1)), restored.snapshot().removedTags)
        restored.add("new")
        restored.merge(snapshot)
        assertEquals(setOf("kept", "new"), restored.read())
        assertEquals(OrSetTag("A", 3), restored.snapshot().additions.single { it.element == "new" }.tag)
    }

    @Test
    fun growOnlySetRestoresItsElements() {
        val codec = CrdtSnapshotJson.gSetForStrings()
        val snapshot = codec.decode(source("g-set"))
        val restored = GSet<String>().apply { merge(snapshot) }
        assertEquals(setOf("existing"), restored.read())
        restored.add("new")
        restored.merge(snapshot)
        assertEquals(setOf("existing", "new"), restored.read())
    }

    @Test
    fun growOnlyCounterContinuesItsRestoredComponent() {
        val codec = CrdtSnapshotJson.gCounter()
        val snapshot = codec.decode(source("g-counter"))
        val restored = GCounter("A").apply { merge(snapshot) }
        assertEquals(7L, restored.read())
        restored.increment(2)
        restored.merge(snapshot)
        assertEquals(9L, restored.read())
        assertEquals(6L, restored.snapshot().components.getValue("A"))
    }

    @Test
    fun positiveNegativeCounterRetainsBothComponentMaps() {
        val codec = CrdtSnapshotJson.pnCounter()
        val snapshot = codec.decode(source("pn-counter"))
        val restored = PnCounter("A").apply { merge(snapshot) }
        assertEquals(-5L, restored.read())
        restored.decrement(1)
        restored.merge(snapshot)
        assertEquals(-6L, restored.read())
    }

    @Test
    fun registerContinuesItsRestoredClock() {
        val codec = CrdtSnapshotJson.lwwRegisterForStrings()
        val snapshot = codec.decode(source("lww-register"))
        val restored = LwwRegister<String>("A").apply { merge(snapshot) }
        assertEquals("winner", restored.read())
        restored.write("new")
        restored.merge(snapshot)
        assertEquals("new", restored.read())
        assertEquals(2L, restored.snapshot().entry?.clock)
    }

    @Test
    fun textRetainsTheDeletionAndContinuesItsRestoredClock() {
        val codec = CrdtSnapshotJson.text()
        val snapshot = codec.decode(source("replicated-text"))
        val restored = ReplicatedText("A").apply { merge(snapshot) }
        assertEquals("🌍y!", restored.read())
        restored.insert(3, "?")
        restored.merge(snapshot)
        assertEquals("🌍y!?", restored.read())
        assertEquals(5L, restored.snapshot().entries.single { it.symbol == "?" }.id.clock)
    }

    private fun source(kind: String): String = released.getValue(kind).toString()
}
