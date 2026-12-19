package io.github.radonious.replicanto.postgres

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BaselineWorkloadTest {
    @Test
    fun generatesRepeatableEffectiveWritesAndComputesPercentiles() {
        val initial = setOf("first", "second")
        val writes = baselineWorkload(42, initial, 100)
        assertEquals(writes, baselineWorkload(42, initial, 100))
        val active = initial.toMutableSet()
        writes.forEach { assertTrue(it.applyTo(active)) }
        assertEquals(initial.size, active.size)
        assertEquals(5L, percentile((1L..10).toList(), 0.5))
        assertEquals(95L, percentile((1L..100).toList().reversed(), 0.95))
        assertEquals(99L, percentile((1L..100).toList(), 0.99))
    }
}

class SingleNodeBenchmarkTest {
    @Test
    fun bothModesReachTheSameStateAndStoreOnlyApplicableTables() {
        val settings = BaselineSettings(8, 4, 12, 1, 42)
        val plain = runBaseline(settings, 1, BaselineMode.PLAIN)
        val crdt = runBaseline(settings, 1, BaselineMode.OR_SET)
        assertEquals(plain.visible, crdt.visible)
        assertEquals(settings.writes, plain.latencies.size)
        assertEquals(settings.writes, crdt.latencies.size)
        assertTrue(plain.latencies.all { it > 0 } && crdt.latencies.all { it > 0 })
        assertEquals(setOf("benchmark_team"), plain.storage.map { it.table }.toSet())
        assertEquals(1L, crdt.storage.single { it.table == "replicanto_crdt_state" }.rows)
        assertEquals(0L, crdt.storage.single { it.table == "replicanto_applied_operation" }.rows)
        assertEquals(0L, crdt.storage.single { it.table == "replicanto_sync_object" }.rows)
        assertEquals(0L, crdt.storage.single { it.table == "replicanto_sync_peer" }.rows)
    }

    @Test
    fun transactionRollbackPreservesVisibleStateInBothModes() {
        for (mode in BaselineMode.entries) BaselineDatabase(mode).use { database ->
            database.initialize(setOf("initial"))
            assertFailsWith<IllegalStateException> { database.write(BaselineWrite(true, "rolled-back"), rollback = true) }
            assertEquals(setOf("initial"), database.visible())
            if (mode == BaselineMode.OR_SET) assertEquals(setOf("initial"), database.snapshotVisible())
            database.write(BaselineWrite(true, "committed"))
            assertEquals(setOf("initial", "committed"), database.visible())
            if (mode == BaselineMode.OR_SET) assertEquals(database.visible(), database.snapshotVisible())
        }
    }
}
