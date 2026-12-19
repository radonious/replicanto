package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.sync.SyncMode
import java.util.UUID
import kotlin.random.Random

internal data class ChainScenario(
    val nodes: Int = 4,
    val writers: List<Int> = (0 until nodes).toList(),
    val profile: String = "total",
    val rate: Int = 16,
    val loadMs: Int = 1000,
    val partitionMs: Int = 0,
    val intervalMs: Int = 100,
    val size: Int = 16,
    val timeoutMs: Int = 30000,
    val repeats: Int = 1,
    val seed: Long = 42,
    val mode: String = "both",
) {
    init {
        require(nodes in setOf(1, 2, 4, 8, 16))
        require(writers.isNotEmpty() && writers.distinct() == writers && writers.all { it in 0 until nodes })
        require(profile in setOf("total", "perNode"))
        require(rate > 0 && loadMs > 0 && intervalMs > 0 && size >= 0 && timeoutMs > 0 && repeats > 0)
        require(partitionMs >= 0 && (nodes > 1 || partitionMs == 0))
        require(mode in setOf("both", "full", "delta"))
    }

    val totalRate = Math.multiplyExact(rate, if (profile == "total") 1 else writers.size)
    val count = Math.toIntExact(totalRate.toLong() * loadMs / 1000).also {
        require(it >= writers.size) { "Увеличьте длительность или темп до одной операции на каждого писателя." }
    }

    fun modes(run: Int): List<SyncMode> = when (mode) {
        "full" -> listOf(SyncMode.FULL)
        "delta" -> listOf(SyncMode.DELTA_IF_AVAILABLE)
        else -> listOf(SyncMode.FULL, SyncMode.DELTA_IF_AVAILABLE).let { if (run % 2 == 0) it else it.reversed() }
    }

    fun workload(run: Int): List<ChainWrite> {
        val random = Random(seed + run)
        val order = writers.shuffled(random)
        return List(count) { index ->
            val node = order[index % order.size]
            val round = index / order.size
            val removed = (round / 2) * order.size + index % order.size
            val element = if (round % 2 == 1 && removed < size) "item-$removed" else "new-$node-${round / 2}"
            ChainWrite(node, UUID(random.nextLong(), random.nextLong()), element, round % 2 == 0,
                (index + 1L) * 1_000_000_000L / totalRate)
        }
    }

    companion object {
        fun parse(values: Map<String, String>): ChainScenario {
            val options = values.toMutableMap()
            fun int(name: String, default: Int) = options.remove(name)?.toInt() ?: default
            val nodes = int("nodes", 4)
            require(nodes in setOf(1, 2, 4, 8, 16))
            val writers = options.remove("writers")?.split(',')?.map { it.single() - 'A' } ?: (0 until nodes).toList()
            val scenario = ChainScenario(nodes, writers, options.remove("profile") ?: "total",
                int("rate", 16), int("loadMs", 1000), int("partitionMs", 0), int("intervalMs", 100),
                int("size", 16), int("timeoutMs", 30000), int("repeats", 1),
                options.remove("seed")?.toLong() ?: 42L, options.remove("mode") ?: "both")
            require(options.isEmpty()) { "Неизвестные параметры chain: ${options.keys}" }
            return scenario
        }
    }
}

internal data class ChainWrite(val node: Int, val id: UUID, val element: String, val add: Boolean, val offsetNs: Long)

internal fun replicaName(index: Int) = ('A' + index).toString()

internal fun initialState(size: Int) = OrSet<String>("A").apply {
    repeat(size) { add("item-$it") }
}

internal fun expectedState(size: Int, writes: List<ChainWrite>): OrSet<String> {
    val result = initialState(size)
    val baseline = result.snapshot()
    for ((node, operations) in writes.groupBy { it.node }) {
        val local = OrSet<String>(replicaName(node))
        local.merge(baseline)
        for (write in operations) {
            if (write.add) local.add(write.element) else local.remove(write.element)
        }
        result.merge(local.snapshot())
    }
    return result
}
