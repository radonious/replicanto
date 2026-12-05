package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.OrSetAddition
import io.github.radonious.replicanto.OrSetSnapshot
import io.github.radonious.replicanto.OrSetTag
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.long
import kotlinx.serialization.json.jsonPrimitive

class FourReplicaTest {
    private val evidence = Path.of(System.getProperty("replicanto.test.evidence"))
    private val a1 = OrSetTag("A", 1)
    private val d1 = OrSetTag("D", 1)
    private val first = OrSetSnapshot(setOf(OrSetAddition("email-outage", a1)), emptySet())
    private val concurrent = first.copy(additions = first.additions + OrSetAddition("email-outage", d1))

    @Test
    fun forwardsAcrossTheChainAndConvergesAfterPartition() {
        ActiveActiveStand(evidence, fourReplicas = true).use { stand ->
            stand.start()
            val (a, b, c, d) = stand.nodes
            val create = UUID(0, 401)
            val firstClose = UUID(0, 402)
            val activate = UUID(0, 403)
            val secondClose = UUID(0, 404)
            val report = mutableListOf(
                "| Шаг | Узел | Видимое множество | Добавления | Метки удаления |",
                "| --- | --- | --- | --- | --- |",
            )

            fun checkpoint(label: String, nodes: List<ActiveActiveStand.ReplicaNode>,
                           view: Set<String>, snapshot: OrSetSnapshot<String>) {
                nodes.forEach { node ->
                    val expected = TeamView(teamId, TEAM_NAME, view)
                    val stored = node.db.state()
                    assertEquals(expected, node.view(), "$label, ${node.id}, HTTP")
                    assertEquals(listOf(expected), stored.teams, "$label, ${node.id}, PostgreSQL")
                    assertEquals(TeamSnapshot(teamId, TEAM_NAME, snapshot), TeamSnapshotJson.decode(node.export()),
                        "$label, ${node.id}, полный снимок по HTTP")
                    assertEquals(listOf(StoredSnapshot("team", teamId, "active_incidents", snapshot)), stored.snapshots,
                        "$label, ${node.id}, полный снимок в PostgreSQL")
                    report += "| $label | ${node.id} | ${view.joinToString().ifEmpty { "∅" }} | " +
                        "${snapshot.additions.map { it.tag }.formatTags()} | ${snapshot.removedTags.formatTags()} |"
                }
                println("$label проверено через HTTP и JDBC на ${nodes.joinToString { it.id }}.")
            }

            a.request("POST", "/teams",
                """{"id":"$teamId","operationId":"$create","name":"$TEAM_NAME","incidentId":"email-outage"}""")
            a.cycle(1)
            c.request("GET", "/teams/$teamId", expect = 404)
            d.request("GET", "/teams/$teamId", expect = 404)
            b.cycle(2)
            d.request("GET", "/teams/$teamId", expect = 404)
            c.cycle(2)
            checkpoint("Доставка из A в D", stand.nodes, setOf("email-outage"), first)

            b.linkTo(c, false)
            c.linkTo(b, false)
            a.incident("close", firstClose)
            d.incident("activate", activate)
            a.cycle(1)
            d.cycle(1)
            b.cycle(1)
            c.cycle(1)
            checkpoint("Разрыв связи, часть A–B", listOf(a, b), emptySet(), first.copy(removedTags = setOf(a1)))
            checkpoint("Разрыв связи, часть C–D", listOf(c, d), setOf("email-outage"), concurrent)

            b.linkTo(c, true)
            c.linkTo(b, true)
            b.cycle(2)
            c.cycle(2)
            b.cycle(2)
            val merged = concurrent.copy(removedTags = setOf(a1))
            checkpoint("После восстановления связи", stand.nodes, setOf("email-outage"), merged)
            val old = a.export()

            a.incident("close", secondClose)
            a.cycle(1)
            b.cycle(2)
            c.cycle(2)
            assertEquals("1", json(a.request("POST", "/sync/replay", old))["sent"].toString())
            b.cycle(2)
            c.cycle(2)
            checkpoint("После удаления и повтора старого снимка", stand.nodes, emptySet(),
                concurrent.copy(removedTags = setOf(a1, d1)))
            val commands = mapOf("A" to setOf(create, firstClose, secondClose), "D" to setOf(activate))
            stand.nodes.forEach { node ->
                assertEquals(node.id, node.db.identity())
                assertEquals(commands[node.id].orEmpty(), node.db.state().journal.map { it.id }.toSet(),
                    "${node.id}, журнал местных команд")
            }
            evidence.resolve("states.md").writeText(report.joinToString("\n", postfix = "\n"))
        }
    }

    @Test
    fun fullAndDeltaRecoverAfterRestartAndReportPilotMetrics() {
        val columns = listOf("Режим", "Байты запросов", "Байты ответов", "Время сходимости, мс")
        val results = listOf(
            "| ${columns.joinToString(" | ")} |",
            "| --- | --- | --- | --- |",
            restartScenario(false),
            restartScenario(true),
        )
        evidence.resolve("pilot.md").writeText(results.joinToString("\n", postfix = "\n"))
    }

    private fun restartScenario(delta: Boolean): String {
        val mode = if (delta) "delta" else "full"
        ActiveActiveStand(evidence.resolve(mode), fourReplicas = true, deltaExchange = delta).use { stand ->
            stand.start()
            val (a, b, c, d) = stand.nodes
            a.request("POST", "/teams",
                """{"id":"$teamId","operationId":"${UUID(0, 501)}","name":"$TEAM_NAME","incidentId":"email-outage"}""")
            a.cycle(1)
            b.cycle(2)
            c.cycle(2)
            d.cycle(1)

            b.linkTo(c, false)
            c.linkTo(b, false)
            a.incident("close", UUID(0, 502))
            d.incident("activate", UUID(0, 503))
            a.stop()
            a.start()
            d.stop()
            d.start()
            a.cycle(1)
            d.cycle(1)
            assertEquals(emptySet(), b.view().activeIncidents)
            assertEquals(setOf("email-outage"), c.view().activeIncidents)
            if (delta) b.db.forgetReceipts()
            val before = stand.nodes.map { it.metrics() }
            val start = System.nanoTime()
            b.linkTo(c, true)
            c.linkTo(b, true)
            b.cycle(2)
            c.cycle(2)
            b.cycle(2)
            val expected = concurrent.copy(removedTags = setOf(a1))
            for (node in stand.nodes) {
                assertEquals(expected, node.db.state().snapshots.single().state, node.id)
                assertEquals(expected, TeamSnapshotJson.decode(node.export()).activeIncidents, node.id)
            }
            val elapsed = (System.nanoTime() - start) / 1_000_000L
            val after = stand.nodes.map { it.metrics() }
            if (delta) {
                assertTrue(after[2].value("deltaRequests") > before[2].value("deltaRequests"))
                assertTrue(after[2].value("fullRequests") > before[2].value("fullRequests"),
                    "Узел C должен повторить полный снимок после потери подтверждения в B.")
            }
            val sent = after.sumOf { it.value("sentBytes") } - before.sumOf { it.value("sentBytes") }
            val received = after.sumOf { it.value("receivedBytes") } - before.sumOf { it.value("receivedBytes") }
            val beforeClose = a.export()
            a.incident("close", UUID(0, 504))
            a.cycle(1)
            b.cycle(2)
            c.cycle(2)
            assertEquals("1", json(a.request("POST", "/sync/replay", beforeClose))["sent"].toString())
            b.cycle(2)
            c.cycle(2)
            val removed = concurrent.copy(removedTags = setOf(a1, d1))
            for (node in stand.nodes) {
                assertEquals(removed, node.db.state().snapshots.single().state, node.id)
                assertEquals(emptySet(), node.view().activeIncidents, node.id)
            }
            return "| $mode | $sent | $received | $elapsed |"
        }
    }

    private fun ActiveActiveStand.ReplicaNode.metrics() = json(request("GET", "/sync/metrics"))
    private fun kotlinx.serialization.json.JsonObject.value(key: String) = getValue(key).jsonPrimitive.long

    @Test
    fun continuesSendingToHealthyNeighborWhenAnotherIsDown() {
        ActiveActiveStand(evidence.resolve("unavailable-neighbor"), fourReplicas = true).use { stand ->
            stand.start()
            val (a, b, c, d) = stand.nodes
            a.stop()
            b.request("POST", "/teams",
                """{"id":"$teamId","operationId":"${UUID(0, 405)}","name":"$TEAM_NAME","incidentId":"email-outage"}""")
            b.request("POST", "/sync/run", expect = 503)
            assertEquals(setOf("email-outage"), c.view().activeIncidents)
            d.request("GET", "/teams/$teamId", expect = 404)
            c.cycle(2)
            assertEquals(setOf("email-outage"), d.view().activeIncidents)
        }
    }

    private fun ActiveActiveStand.ReplicaNode.linkTo(peer: ActiveActiveStand.ReplicaNode, enabled: Boolean) {
        request("POST", "/sync/link", """{"peer":"${peer.uri("")}","enabled":$enabled}""")
    }

    private fun ActiveActiveStand.ReplicaNode.cycle(expectedDeliveries: Int) {
        assertEquals("$expectedDeliveries", json(request("POST", "/sync/run"))["sent"].toString(), id)
    }

    private fun ActiveActiveStand.ReplicaNode.incident(command: String, operationId: UUID) {
        val response = request("POST", "/teams/$teamId/$command",
            """{"operationId":"$operationId","incidentId":"email-outage"}""")
        assertEquals("APPLIED", json(response).string("result"), id)
    }

    private fun Collection<OrSetTag>.formatTags(): String =
        sortedBy { it.replicaId }.joinToString { "${it.replicaId}:${it.counter}" }.ifEmpty { "∅" }
}
