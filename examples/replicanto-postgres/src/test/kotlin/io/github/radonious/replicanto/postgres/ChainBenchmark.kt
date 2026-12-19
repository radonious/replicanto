package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.sync.SyncFormat
import io.github.radonious.replicanto.sync.SyncMode
import io.github.radonious.replicanto.sync.SyncOutcome
import io.github.radonious.replicanto.sync.SyncStage
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.appendText
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test

class ChainBenchmark {
    @Test
    fun runConfiguredSeries() {
        val options = System.getProperties().stringPropertyNames().filter { it.startsWith("chain.") }
            .associate { it.removePrefix("chain.") to System.getProperty(it) }
        check(series(ChainScenario.parse(options)).all { it.success })
    }
}

class ChainSmokeTest {
    @Test
    fun singleNodeAndRestoredChains() {
        for (nodes in listOf(1, 2, 4)) {
            val scenario = ChainScenario(nodes, rate = 40, loadMs = 200, intervalMs = 50,
                partitionMs = if (nodes == 1) 0 else 350, timeoutMs = 10000)
            val (full, delta) = series(scenario)
            check(full.success && delta.success)
            check(full.completed == 8 && delta.completed == 8)
            check(full.delta == 0L)
            if (nodes == 1) {
                check(full.bytes == 0L && delta.bytes == 0L)
            } else {
                check(full.bytes > 0 && full.full > 0 && delta.bytes > 0 && delta.delta > 0)
                check(full.restoredNs >= 350_000_000 && delta.restoredNs >= 350_000_000)
            }
        }
    }
}

private fun series(config: ChainScenario): List<ChainResult> {
    val root = Path.of(System.getProperty("replicanto.test.evidence")).createDirectories()
    val dir = Files.createTempDirectory(root, "chain-${config.nodes}-")
    dir.resolve("configuration.txt").writeText("$config\ntopology=chain\njvm=shared\ninitialRemoved=0\njava=${System.getProperty("java.version")}\n")
    val results = dir.resolve("runs.csv")
    results.writeText("repeat,seed,mode,planned,completed,write_ns,ops_per_second,restored_ns,convergence_ns," +
        "request_bytes,response_bytes,bytes_per_op,full_requests,delta_requests,retries,fallbacks,http_errors," +
        "coordinator_errors,status\n")
    return buildList {
        repeat(config.repeats) { run ->
            val writes = config.workload(run)
            for (mode in config.modes(run)) {
                val name = if (mode == SyncMode.FULL) "full" else "delta"
                val output = dir.resolve("${run + 1}-$name").createDirectories()
                val result = ChainResult(config, mode, writes)
                result.execute(output)
                results.appendText("${run + 1},${config.seed + run},$name,${result.row()}\n")
                add(result)
            }
        }
    }
}

private class ChainResult(
    private val config: ChainScenario,
    mode: SyncMode,
    private val writes: List<ChainWrite>,
) {
    private val stand = ChainStand(config, mode)
    private val started = LongArray(writes.size)
    private val finished = LongArray(writes.size)
    private var status = "error"
    var restoredNs = 0L
        private set
    private var convergenceNs: Long? = null
    val completed get() = finished.count { it > 0 }
    val success get() = status == "ok"
    private val attempts by lazy { stand.metrics.snapshot().filterKeys { it.stage == SyncStage.HTTP_ATTEMPT } }
    val bytes get() = attempts.values.sumOf { it.payloadBytes }
    val full get() = attempts.filterKeys { it.format == SyncFormat.FULL }.values.sumOf { it.count }
    val delta get() = attempts.filterKeys { it.format == SyncFormat.DELTA }.values.sumOf { it.count }

    fun execute(dir: Path) {
        try {
            stand.use {
                it.prepare()
                measure()
            }
        } catch (failure: Exception) {
            status = "error"
            dir.resolve("error.log").writeText(failure.stackTraceToString())
        }
        if (stand.failures.isNotEmpty()) dir.resolve("coordinator.log").writeText(stand.failures.joinToString("\n"))
        dir.resolve("operations.csv").toFile().bufferedWriter().use { output ->
            output.appendLine("index,node,operation_id,action,element,planned_ns,start_ns,commit_ns")
            writes.forEachIndexed { i, op ->
                val action = if (op.add) "add" else "remove"
                output.appendLine("$i,${replicaName(op.node)},${op.id},$action,${op.element},${op.offsetNs}," +
                    "${started[i]},${finished[i]}")
            }
        }
        dir.resolve("metrics.csv").toFile().bufferedWriter().use { output ->
            output.appendLine("replica,peer,stage,format,outcome,count,bytes,total_ns,max_ns,retries,fallbacks")
            for ((key, value) in stand.metrics.snapshot()) {
                output.appendLine(listOf(key.replicaId, key.peerId, key.stage, key.format ?: "", key.outcome,
                    value.count, value.payloadBytes, value.totalElapsedNanos, value.maxElapsedNanos,
                    value.retries, value.fallbacks).joinToString(","))
            }
        }
    }

    private fun measure() {
        val expected = expectedState(config.size, writes)
        val clients = writes.indices.groupBy { writes[it].node }
        stand.start()
        val start = System.nanoTime()
        fun elapsed() = System.nanoTime() - start
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val jobs = clients.values.map { indices ->
                pool.submit {
                    for (i in indices) {
                        TimeUnit.NANOSECONDS.sleep(writes[i].offsetNs - elapsed())
                        started[i] = elapsed()
                        stand.apply(writes[i])
                        finished[i] = elapsed()
                    }
                }
            }
            if (config.partitionMs > 0) {
                TimeUnit.NANOSECONDS.sleep(config.partitionMs * 1_000_000L - elapsed())
                restoredNs = elapsed()
                stand.restore()
            }
            jobs.forEach { it.get() }
        }
        val origin = if (config.partitionMs > 0) restoredNs else finished.max()
        val timeout = config.timeoutMs * 1_000_000L
        status = "timeout"
        while (elapsed() - origin <= timeout) {
            if (stand.converged(expected)) {
                val duration = elapsed() - origin
                if (duration <= timeout) {
                    convergenceNs = duration
                    status = "ok"
                }
                return
            }
            Thread.sleep(10)
        }
    }

    fun row(): String {
        val elapsed = finished.max()
        val rate = if (elapsed == 0L) "" else completed * 1e9 / elapsed
        val perOperation = if (completed == 0) "" else bytes.toDouble() / completed
        val fallbacks = stand.metrics.snapshot().filterKeys { it.stage == SyncStage.EXCHANGE }.values.sumOf { it.fallbacks }
        val errors = attempts.filterKeys { it.outcome == SyncOutcome.ERROR }.values.sumOf { it.count }
        return listOf(writes.size, completed, elapsed, rate, restoredNs, convergenceNs ?: "", bytes, 0, perOperation,
            full, delta, attempts.values.sumOf { it.retries }, fallbacks, errors, stand.failures.size, status)
            .joinToString(",")
    }
}
