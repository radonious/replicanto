package io.github.radonious.replicanto.postgres

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ChainScenarioTest {
    @Test
    fun invalidParametersAreRejected() {
        for ((key, value) in mapOf("nodes" to "3", "writers" to "A,A", "rate" to "0", "partitionMs" to "-1",
            "size" to "-1", "mode" to "fast", "profile" to "fixed", "intervalMs" to "0", "unknown" to "1")) {
            assertFailsWith<IllegalArgumentException> { ChainScenario.parse(mapOf(key to value)) }
        }
        assertFailsWith<IllegalArgumentException> { ChainScenario(nodes = 1, partitionMs = 1) }
        assertFailsWith<IllegalArgumentException> { ChainScenario(nodes = 2, writers = listOf(2)) }
    }

    @Test
    fun matchedPairsAndScaling() {
        for (nodes in listOf(1, 2, 4, 8, 16)) {
            val config = ChainScenario(nodes, rate = 16)
            val writes = config.workload(0)
            assertEquals(16, writes.size)
            assertEquals(writes, config.copy(mode = "delta").workload(0))
            assertNotEquals(writes, config.workload(1))
            assertTrue(writes.zipWithNext().all { (a, b) -> a.offsetNs < b.offsetNs })
            val scaled = config.copy(profile = "perNode").workload(0)
            assertEquals((0 until nodes).associateWith { 16 }, scaled.groupingBy { it.node }.eachCount())
        }
    }

    @Test
    fun selectedWritersRemoveObservedElements() {
        val config = ChainScenario.parse(mapOf("writers" to "A,D", "size" to "2", "rate" to "8"))
        val writes = config.workload(0)
        assertEquals(setOf(0, 3), writes.map { it.node }.toSet())
        val expected = expectedState(config.size, writes)
        assertEquals(setOf("new-0-0", "new-3-0"), expected.read())
        assertEquals(4, expected.snapshot().removedTags.size)
    }
}
