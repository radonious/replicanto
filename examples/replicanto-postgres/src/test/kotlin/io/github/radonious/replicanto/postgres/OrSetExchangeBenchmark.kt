package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetSnapshot
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.appendText
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

class OrSetExchangeBenchmark {
    private val evidence = Path.of(System.getProperty("replicanto.test.evidence"))
    private val window = 12.seconds
    private val cycleInterval = 250.milliseconds
    private val partitionHold = 500.milliseconds

    @Test
    fun compareFourReplicas() {
        val repeats = System.getProperty("replicanto.benchmark.repeats").toInt()
        val seed = System.getProperty("replicanto.benchmark.seed").toLong()
        require(repeats > 0) { "Количество повторов должно быть положительным." }
        evidence.createDirectories()
        val revision = runCatching {
            val git = ProcessBuilder("git", "rev-parse", "HEAD").start()
            val hash = git.inputStream.bufferedReader().use { it.readText().trim() }
            if (git.waitFor() == 0) hash else "unknown"
        }.getOrDefault("unknown")
        evidence.resolve("configuration.txt").writeText(
            "revision=$revision\nprotocol=peer\nseed=$seed\nrepeats=$repeats\nvisible=16,96\n" +
                "writeIntervalMs=250,750\nwindowMs=${window.inWholeMilliseconds}\n" +
                "cycleIntervalMs=${cycleInterval.inWholeMilliseconds}\npartitionHoldMs=${partitionHold.inWholeMilliseconds}\n" +
                "java=${System.getProperty("java.version")}\nos=${System.getProperty("os.name")}\n",
        )
        val output = evidence.resolve("runs.csv")
        output.writeText(
            "seed,repeat,mode,network,initial_visible,initial_additions,initial_removed,write_interval_ms," +
                "data_window_ms,write_elapsed_ms,convergence_ms,request_bytes,response_bytes,full_requests," +
                "delta_requests,status\n",
        )
        for (repeat in 1..repeats) {
            for (size in listOf(16, 96)) {
                for (interval in listOf(250.milliseconds, 750.milliseconds)) {
                    for (partition in listOf(false, true)) {
                        val modes = if (repeat % 2 == 1) listOf(false, true) else listOf(true, false)
                        val scenario = Scenario(seed + repeat - 1, repeat, size, interval, partition)
                        for (delta in modes) {
                            val row = runScenario(scenario, delta).joinToString(",")
                            output.appendText("$row\n")
                            println(row)
                        }
                    }
                }
            }
        }
    }

    private fun runScenario(scenario: Scenario, delta: Boolean): List<Any> {
        val mode = if (delta) "delta" else "full"
        val network = if (scenario.partition) "partition" else "normal"
        val label = "${scenario.repeat}-${scenario.size}-${scenario.interval.inWholeMilliseconds}-$network-$mode"
        ActiveActiveStand(evidence.resolve(label), fourReplicas = true, deltaExchange = delta).use { stand ->
            stand.start()
            val nodes = stand.nodes
            val (a, b, c) = nodes
            val baseline = prepareInitialState(nodes, scenario.size)
            val commands = workload(scenario.seed, scenario.size)
            val expected = expectedState(baseline, commands)
            if (scenario.partition) {
                b.linkTo(c, false)
                c.linkTo(b, false)
            }
            val initialCounters = counters(nodes)
            val start = TimeSource.Monotonic.markNow()
            var nextExchange = cycleInterval
            for ((index, command) in commands.withIndex()) {
                val writeAt = scenario.interval * (index + 1)
                while (nextExchange < writeAt && start.elapsedNow() < writeAt) {
                    waitUntil(start, nextExchange)
                    exchange(nodes)
                    nextExchange = maxOf(nextExchange + cycleInterval, start.elapsedNow())
                }
                waitUntil(start, writeAt)
                val target = if (command.replica == "A") a else nodes.last()
                target.write(command.action, UUID(0, 10_000L + index), command.element)
            }
            val writesFinished = start.elapsedNow()
            if (scenario.partition) {
                waitUntil(start, writesFinished + partitionHold)
                b.linkTo(c, true)
                c.linkTo(b, true)
            }
            val convergenceStart = start.elapsedNow()
            var convergedAt: Duration? = null
            var nextPoll = maxOf(nextExchange, convergenceStart)
            while (nextPoll < window && start.elapsedNow() < window) {
                waitUntil(start, nextPoll)
                if (start.elapsedNow() >= window) break
                exchange(nodes)
                if (convergedAt == null && nodes.all { it.snapshot() == expected }) {
                    convergedAt = start.elapsedNow().takeIf { it <= window }
                }
                nextPoll = maxOf(nextPoll + cycleInterval, start.elapsedNow())
            }
            waitUntil(start, window)
            val observedWindow = start.elapsedNow()
            val measured = counters(nodes).zip(initialCounters, Long::minus)
            val persisted = nodes.all { it.db.state().snapshots.single().state == expected }
            val status = when {
                convergedAt != null && persisted -> "converged"
                convergedAt != null -> "state_mismatch"
                else -> "deadline"
            }
            return listOf(
                scenario.seed, scenario.repeat, mode, network, scenario.size, baseline.additions.size,
                baseline.removedTags.size, scenario.interval.inWholeMilliseconds, observedWindow.inWholeMilliseconds,
                writesFinished.inWholeMilliseconds, convergedAt?.minus(convergenceStart)?.inWholeMilliseconds ?: "",
            ) + measured + status
        }
    }

    private fun prepareInitialState(
        nodes: List<ActiveActiveStand.ReplicaNode>,
        size: Int,
    ): OrSetSnapshot<String> {
        val a = nodes.first()
        val initial = OrSet<String>("A")
        val create = UUID(0, 1)
        a.request("POST", "/teams",
            """{"id":"$teamId","operationId":"$create","name":"$TEAM_NAME","incidentId":"I0"}""")
        initial.add("I0")
        for (index in 1 until size) {
            a.write("activate", UUID(0, index + 1L), "I$index")
            initial.add("I$index")
        }
        for (index in 0 until size / 4) {
            a.write("activate", UUID(1, index.toLong()), "closed-$index")
            a.write("close", UUID(2, index.toLong()), "closed-$index")
            initial.add("closed-$index")
            initial.remove("closed-$index")
        }
        exchange(nodes)
        exchange(nodes.asReversed())
        val baseline = initial.snapshot()
        nodes.forEach { assertEquals(baseline, it.snapshot(), "Начальное состояние ${it.id}") }
        return baseline
    }

    private fun workload(seed: Long, size: Int): List<Write> {
        val removals = (0 until size).shuffled(Random(seed)).take(4)
        // Удаления касаются разных начальных элементов. Два новых элемента независимо добавляют A и D.
        return removals.flatMapIndexed { index, removed ->
            val replica = if (index % 2 == 0) "A" else "D"
            listOf(Write(replica, "activate", "new-${index / 2}"), Write(replica, "close", "I$removed"))
        }
    }

    private fun expectedState(baseline: OrSetSnapshot<String>, commands: List<Write>): OrSetSnapshot<String> {
        val expected = OrSet<String>("observer")
        for ((replica, writes) in commands.groupBy(Write::replica)) {
            val local = OrSet<String>(replica)
            local.merge(baseline)
            for (write in writes) {
                if (write.action == "activate") local.add(write.element) else local.remove(write.element)
            }
            expected.merge(local.snapshot())
        }
        return expected.snapshot()
    }

    private fun waitUntil(start: TimeSource.Monotonic.ValueTimeMark, target: Duration) {
        val remaining = target - start.elapsedNow()
        if (remaining.isPositive()) Thread.sleep(remaining.inWholeMilliseconds.coerceAtLeast(1))
    }

    private fun exchange(nodes: List<ActiveActiveStand.ReplicaNode>) {
        nodes.forEach { it.request("POST", "/sync/run") }
    }

    private fun counters(nodes: List<ActiveActiveStand.ReplicaNode>): List<Long> {
        val metrics = nodes.map { json(it.request("GET", "/sync/metrics")) }
        return listOf("sentBytes", "receivedBytes", "fullRequests", "deltaRequests").map { key ->
            metrics.sumOf { it.getValue(key).jsonPrimitive.long }
        }
    }

    private fun ActiveActiveStand.ReplicaNode.write(action: String, id: UUID, element: String) {
        val response = request("POST", "/teams/$teamId/$action",
            """{"operationId":"$id","incidentId":"$element"}""")
        assertEquals("APPLIED", json(response).string("result"))
    }

    private fun ActiveActiveStand.ReplicaNode.snapshot() = TeamSnapshotJson.decode(export()).activeIncidents

    private fun ActiveActiveStand.ReplicaNode.linkTo(peer: ActiveActiveStand.ReplicaNode, enabled: Boolean) {
        request("POST", "/sync/link", """{"peer":"${peer.uri("")}","enabled":$enabled}""")
    }

    private data class Scenario(val seed: Long, val repeat: Int, val size: Int, val interval: Duration, val partition: Boolean)
    private data class Write(val replica: String, val action: String, val element: String)
}
