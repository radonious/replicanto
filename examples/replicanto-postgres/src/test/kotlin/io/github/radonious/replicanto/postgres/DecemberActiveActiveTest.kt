package io.github.radonious.replicanto.postgres

import com.sun.net.httpserver.HttpServer
import io.github.radonious.replicanto.OrSetAddition
import io.github.radonious.replicanto.OrSetSnapshot
import io.github.radonious.replicanto.OrSetTag
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DecemberActiveActiveTest {
    private val evidence: Path = Path.of(System.getProperty("replicanto.test.evidence"))
    private val a1 = OrSetTag("A", 1)
    private val b1 = OrSetTag("B", 1)
    private val create = UUID(0, 101)
    private val firstClose = UUID(0, 102)
    private val activate = UUID(0, 103)
    private val secondClose = UUID(0, 104)
    private val createCommand = StoredCommand(create, teamId, "create", json("""{"name":"$TEAM_NAME","incidentId":"email-outage"}"""))
    private val closeA = StoredCommand(firstClose, teamId, "close", json("""{"incidentId":"email-outage"}"""))
    private val activateB = StoredCommand(activate, teamId, "activate", json("""{"incidentId":"email-outage"}"""))
    private val secondCloseA = closeA.copy(id = secondClose)

    @Test
    fun verifiesAllFourteenStepsFromBothApisAndBothDatabases() {
        val dir = evidence.resolve("steps")
        ActiveActiveStand(dir).use { stand ->
            stand.start()
            val a = stand.a
            val b = stand.b
            val report = mutableListOf<String>()
            val initial = Expected(setOf(a1), emptySet(), setOf("email-outage"))
            val closed = Expected(setOf(a1), setOf(a1), emptySet())
            val reactivated = Expected(setOf(a1, b1), emptySet(), setOf("email-outage"))
            val merged = Expected(setOf(a1, b1), setOf(a1), setOf("email-outage"))
            val removed = Expected(setOf(a1, b1), setOf(a1, b1), emptySet())
            var aJournal = emptySet<StoredCommand>()
            var bJournal = emptySet<StoredCommand>()

            fun checkpoint(step: Int, expectedA: Expected?, expectedB: Expected?) {
                report += a.checkpoint(step, expectedA, aJournal)
                report += b.checkpoint(step, expectedB, bJournal)
                println("Шаг $step проверен через HTTP и JDBC на A и B.")
            }

            assertEquals("A", a.db.identity())
            assertEquals("B", b.db.identity())
            assertFalse(a.automatic())
            assertFalse(b.automatic())
            a.link(false)
            b.link(false)
            checkpoint(0, null, null)

            a.createTeam(create)
            aJournal += createCommand
            a.request("POST", "/sync/run", expect = 503)
            b.request("POST", "/sync/run", expect = 503)
            checkpoint(1, initial, null)

            a.link(true)
            b.link(true)
            val firstSnapshot = a.export()
            a.sendCycle()
            checkpoint(2, initial, initial)

            a.request("POST", "/sync/replay", firstSnapshot)
            checkpoint(3, initial, initial)

            a.link(false)
            b.link(false)
            checkpoint(4, initial, initial)

            a.incident("close", firstClose)
            aJournal += closeA
            checkpoint(5, closed, initial)

            b.incident("activate", activate)
            bJournal += activateB
            checkpoint(6, closed, reactivated)

            a.link(true)
            b.link(true)
            a.sendCycle()
            checkpoint(7, closed, merged)

            b.sendCycle()
            checkpoint(8, merged, merged)

            val old = a.export()
            assertEquals(setOf(a1), TeamSnapshotJson.decode(old).activeIncidents.removedTags)
            checkpoint(9, merged, merged)

            a.incident("close", secondClose)
            aJournal += secondCloseA
            checkpoint(10, removed, merged)

            a.sendCycle()
            checkpoint(11, removed, removed)

            b.request("POST", "/sync/replay", old)
            checkpoint(12, removed, removed)

            a.request("POST", "/sync/replay", old)
            checkpoint(13, removed, removed)

            for (node in listOf(a, b)) {
                val stored = node.db.state()
                val exported = node.export()
                node.rollbackActivation { assertEquals(exported, node.export()) }
                assertEquals(stored, node.db.state())
            }

            val beforeA = a.db.state()
            val beforeB = b.db.state()
            a.stop()
            b.stop()
            a.assertWrongIdentityRejected()
            a.start()
            b.start()
            assertEquals("A", a.db.identity())
            assertEquals("B", b.db.identity())
            assertEquals(beforeA, a.db.state())
            assertEquals(beforeB, b.db.state())

            dir.resolve("states.md").writeText(buildString {
                appendLine("# Фактические состояния двух PostgreSQL")
                appendLine()
                appendLine("Реплики A и B работали в отдельных кластерах PostgreSQL ${a.db.version()} и ${b.db.version()}.")
                appendLine("JVM — ${System.getProperty("java.vendor")} ${System.getProperty("java.runtime.version")}.")
                appendLine("UUID команды — `$teamId`. Название — «$TEAM_NAME».")
                appendLine("Метки A:1 и B:1 относятся к email-outage. Размер — полный HTTP-снимок команды в байтах UTF-8.")
                appendLine()
                appendLine("| Шаг | Реплика | Строки команды / снимка | Видимые | Добавления | Удаления | Локальные команды | Байт |")
                appendLine("| --- | --- | ---: | --- | --- | --- | --- | ---: |")
                report.forEach(::appendLine)
            })
            dir.resolve("snapshot-step09.json").writeText(old)
            dir.resolve("snapshot-final-a.json").writeText(a.export())
            dir.resolve("snapshot-final-b.json").writeText(b.export())
        }
    }

    @Test
    fun timerRecoversFromUnavailablePeerAndCanBePaused() {
        ActiveActiveStand(legacyProtocol = true, evidence = evidence.resolve("timer")).use { stand ->
            stand.start()
            val a = stand.a
            val b = stand.b
            assertFalse(a.automatic())
            b.stop()
            a.createTeam(create)
            a.request("POST", "/sync/run", expect = 503)
            assertTrue(json(a.request("POST", "/sync/resume"))["automatic"].toString().toBooleanStrict())
            b.start()
            eventually(Duration.ofSeconds(12)) { b.db.state().teams.singleOrNull()?.activeIncidents == setOf("email-outage") }
            assertFalse(json(a.request("POST", "/sync/pause"))["automatic"].toString().toBooleanStrict())
            assertFalse(b.automatic())

            b.incident("activate", activate)
            b.request("POST", "/sync/resume")
            eventually(Duration.ofSeconds(12)) {
                a.db.state().snapshots.single().state.additions.map { it.tag }.toSet() == setOf(a1, b1)
            }
            b.request("POST", "/sync/pause")
            val before = b.db.state()
            a.incident("close", firstClose)
            assertEquals(before, b.db.state())
            a.sendCycle()
            assertEquals(emptySet(), b.view().activeIncidents)
        }
    }

    @Test
    fun retriesLostAcknowledgementAndRejectsInvalidCommandsAndSnapshots() {
        val proxy = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            proxy.executor = executor
            val releaseFirst = CountDownLatch(1)
            val requests = CopyOnWriteArrayList<ByteArray>()
            val committed = CopyOnWriteArrayList<DatabaseState>()
            HttpClient.newHttpClient().use { forwarding ->
                ActiveActiveStand(legacyProtocol = true, evidence = evidence.resolve("lost-ack"), aPeer = proxy.address.port).use { stand ->
                    val a = stand.a
                    val b = stand.b
                    proxy.createContext("/") { incoming ->
                        incoming.use {
                            val body = incoming.requestBody.readAllBytes()
                            val number = synchronized(requests) { requests.add(body); requests.size }
                            val outbound = HttpRequest.newBuilder(b.uri(incoming.requestURI.path))
                                .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                                .header(REPLICA_ID_HEADER, incoming.requestHeaders.getFirst(REPLICA_ID_HEADER))
                                .PUT(HttpRequest.BodyPublishers.ofByteArray(body)).build()
                            val response = forwarding.send(outbound, HttpResponse.BodyHandlers.ofByteArray())
                            check(response.statusCode() == 200)
                            committed.add(b.db.state())
                            if (number == 1) {
                                check(releaseFirst.await(10, TimeUnit.SECONDS))
                            } else {
                                incoming.sendResponseHeaders(response.statusCode(), response.body().size.toLong())
                                incoming.responseBody.write(response.body())
                            }
                        }
                    }
                    proxy.start()
                    try {
                        stand.start()
                        a.createTeam(create)
                        val first = a.export()
                        a.sendCycle()
                        assertEquals(2, requests.size)
                        assertContentEquals(first.toByteArray(Charsets.UTF_8), requests[0])
                        assertContentEquals(requests[0], requests[1])
                        assertEquals(2, committed.size)
                        assertEquals(committed[0], committed[1])
                        assertEquals(1, committed[0].teams.size)
                        assertEquals(1, committed[0].snapshots.size)
                        assertEquals(emptySet(), committed[0].journal)

                        a.createTeam(create, expected = "ALREADY_APPLIED")
                        a.incident("activate", activate)
                        a.incident("activate", activate, expected = "ALREADY_APPLIED")
                        assertEquals(setOf(a1, OrSetTag("A", 2)), a.tags())
                        assertEquals(setOf(create, activate), a.db.state().journal.map { it.id }.toSet())
                        val another = UUID(0, 105)
                        a.incident("activate", another)
                        assertEquals(setOf(a1, OrSetTag("A", 2), OrSetTag("A", 3)), a.tags())
                        assertEquals(setOf(create, activate, another), a.db.state().journal.map { it.id }.toSet())

                        val unchangedA = a.db.state()
                        val unchangedB = b.db.state()
                        a.request("POST", "/teams/$teamId/activate",
                            """{"operationId":"$activate","incidentId":"I99"}""", 409)
                        a.request("POST", "/teams", createPayload(create, "Другая команда"), 409)
                        a.request("POST", "/teams", createPayload(UUID(0, 999), "Другая команда"), 409)
                        b.request("PUT", "/teams/$teamId/snapshot", first.replace(TEAM_NAME, "Другая команда"), 409)
                        b.request("PUT", "/teams/$teamId/snapshot", first.replace("\"version\":1", "\"version\":2"), 400)
                        b.request("PUT", "/teams/$teamId/snapshot", first.replace("\"removedTags\":[]", """
                            "removedTags":[{"replicaId":"C","counter":1}]
                        """.trim()), 400)
                        b.request("PUT", "/teams/$teamId/snapshot", first.replace("\"team\"", "\"wrong\""), 400)
                        b.request("PUT", "/teams/$teamId/snapshot", first.replace("email-outage", "email\\u0000-outage"), 400)
                        b.request("PUT", "/teams/$teamId/snapshot", "{", 400)
                        b.request("PUT", "/teams/${UUID(0, 999)}/snapshot", first, 400)
                        assertEquals(unchangedA, a.db.state())
                        assertEquals(unchangedB, b.db.state())
                    } finally {
                        releaseFirst.countDown()
                        proxy.stop(0)
                    }
                }
            }
        }
    }

    @Test
    fun rejectsStaleAcknowledgementAfterRestartAndKeepsProgressPerEntity() {
        val proxy = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val second = UUID.fromString("ffffffff-ffff-4fff-8fff-ffffffffffff")
        val previousAck = AtomicReference<String>()
        val replayOld = AtomicBoolean()
        val blockSecond = AtomicBoolean()
        HttpClient.newHttpClient().use { forwarding ->
            ActiveActiveStand(legacyProtocol = true, evidence = evidence.resolve("ack-scope"), aPeer = proxy.address.port, deltaExchange = true).use { stand ->
                val a = stand.a
                val b = stand.b
                proxy.createContext("/") { incoming ->
                    incoming.use {
                        val path = incoming.requestURI.path
                        val body = incoming.requestBody.readAllBytes()
                        val isFirst = path.startsWith("/teams/$teamId/")
                        when {
                            !isFirst && blockSecond.get() -> incoming.sendResponseHeaders(503, -1)
                            isFirst && replayOld.get() -> {
                                incoming.responseHeaders.set(SYNC_REVISION_HEADER, checkNotNull(previousAck.get()))
                                incoming.sendResponseHeaders(200, -1)
                            }
                            else -> {
                                val outbound = HttpRequest.newBuilder(b.uri(path)).timeout(Duration.ofSeconds(5))
                                for (header in listOf("Content-Type", REPLICA_ID_HEADER, SYNC_REVISION_HEADER, SYNC_BASE_HEADER)) {
                                    incoming.requestHeaders.getFirst(header)?.let { outbound.header(header, it) }
                                }
                                val request = outbound.PUT(HttpRequest.BodyPublishers.ofByteArray(body)).build()
                                val response = forwarding.send(request, HttpResponse.BodyHandlers.ofByteArray())
                                response.headers().firstValue(SYNC_REVISION_HEADER).ifPresent {
                                    incoming.responseHeaders.set(SYNC_REVISION_HEADER, it)
                                    if (isFirst) previousAck.set(it)
                                }
                                incoming.sendResponseHeaders(response.statusCode(), response.body().size.toLong())
                                incoming.responseBody.write(response.body())
                            }
                        }
                    }
                }
                proxy.start()
                try {
                    stand.start()
                    a.createTeam(create)
                    a.request("POST", "/teams",
                        """{"id":"$second","operationId":"${UUID(0, 871)}","name":"Second","incidentId":"email-outage"}""")
                    blockSecond.set(true)
                    a.request("POST", "/sync/run", expect = 503)
                    val acknowledgedFirst = checkNotNull(previousAck.get()).toLong()
                    assertEquals(mapOf(teamId to acknowledgedFirst), a.db.acknowledgements())
                    b.request("GET", "/teams/$second", expect = 404)
                    a.request("POST", "/teams/$second/activate",
                        """{"operationId":"${UUID(0, 872)}","incidentId":"I77"}""")
                    a.incident("close", firstClose)
                    a.stop()
                    a.start()

                    replayOld.set(true)
                    a.request("POST", "/sync/run", expect = 503)
                    assertEquals(mapOf(teamId to acknowledgedFirst), a.db.acknowledgements())
                    assertEquals(setOf("email-outage"), b.view().activeIncidents)
                    b.request("GET", "/teams/$second", expect = 404)

                    replayOld.set(false)
                    blockSecond.set(false)
                    a.request("POST", "/sync/run")
                    assertEquals(emptySet(), b.view().activeIncidents)
                    assertEquals(setOf("email-outage", "I77"), b.db.state().teams.single { it.teamId == second }.activeIncidents)
                    assertTrue(a.db.acknowledgements().getValue(teamId) > acknowledgedFirst)
                    assertEquals(setOf(teamId, second), a.db.acknowledgements().keys)
                    assertEquals(a.db.state().snapshots.toSet(), b.db.state().snapshots.toSet())
                } finally {
                    proxy.stop(0)
                }
            }
        }
    }

    @Test
    fun importsPublishedDecemberSnapshotOverOriginalHttpEndpoint() {
        val archived = checkNotNull(javaClass.getResource("/fixtures/december-team-snapshot.json")).readText()
        ActiveActiveStand(legacyProtocol = true, evidence = evidence.resolve("published-team")).use { stand ->
            stand.start()
            for (node in listOf(stand.a, stand.b)) {
                node.request("PUT", "/teams/$teamId/snapshot", archived)
                node.checkpoint(0, Expected(setOf(a1, b1), setOf(a1, b1), emptySet()), emptySet())
            }
        }
    }

    @Test
    fun refusesSnapshotWhenConfiguredPeerUsesTheSameReplicaId() {
        ActiveActiveStand(legacyProtocol = true, evidence = evidence.resolve("same-id"), bId = "A").use { stand ->
            stand.start()
            stand.a.createTeam(create)
            stand.a.request("POST", "/sync/run", expect = 503).also {
                assertTrue("HTTP 409" in json(it).string("error"))
            }
            assertEquals(DatabaseState(emptyList(), emptyList(), emptySet()), stand.b.db.state())
        }
    }

    @Test
    fun replacingAWriterAfterRestoringAnOldSnapshotAvoidsTagReuse() {
        ActiveActiveStand(legacyProtocol = true, evidence = evidence.resolve("replace-writer")).use { stand ->
            stand.start()
            val (a, b) = stand.nodes
            val route = "/teams/$teamId/snapshot"
            a.createTeam(create)
            val backup = a.export()
            val localOnlyId = UUID(0, 202)
            val localOnlyPath = "/teams/$localOnlyId"
            a.request("POST", "/teams",
                """{"id":"$localOnlyId","operationId":"${UUID(0, 203)}","name":"Локальные данные","incidentId":"closed"}""")
            a.request("POST", "$localOnlyPath/close",
                """{"operationId":"${UUID(0, 204)}","incidentId":"closed"}""")
            val localOnlyBackup = a.request("GET", "$localOnlyPath/snapshot")
            b.request("PUT", route, backup)
            a.request("POST", "/teams/$teamId/activate",
                """{"operationId":"$activate","incidentId":"kept-on-B"}""")
            a.incident("close", firstClose)
            b.request("PUT", route, a.export())
            val latest = b.export()
            assertEquals(setOf("kept-on-B"), b.view().activeIncidents)

            a.stop()
            a.db.clean()
            a.start()
            a.request("PUT", route, backup)
            a.request("POST", "/teams/$teamId/activate",
                """{"operationId":"$activate","incidentId":"conflicting-addition"}""")
            val error = b.request("PUT", route, a.export(), expect = 400)
            assertTrue("Conflicting additions for tag" in error)
            assertEquals(latest, b.export())

            a.stop()
            a.db.clean()
            a.start("A-new")
            a.request("PUT", route, latest)
            a.request("PUT", "$localOnlyPath/snapshot", localOnlyBackup)
            val localOnly = a.db.state().snapshots.single { it.teamId == localOnlyId }.state
            assertEquals(setOf(OrSetTag("A", 1)), localOnly.removedTags)
            b.request("PUT", "$localOnlyPath/snapshot", a.request("GET", "$localOnlyPath/snapshot"))
            assertEquals(localOnly, b.db.state().snapshots.single { it.teamId == localOnlyId }.state)
            a.request("POST", "/teams/$teamId/activate",
                """{"operationId":"$activate","incidentId":"new-after-recovery"}""")
            b.request("PUT", route, a.export())
            val stored = a.db.state().snapshots.single { it.teamId == teamId }.state
            assertEquals(setOf(OrSetTag("A", 1)), stored.removedTags)
            assertEquals(setOf(OrSetTag("A", 1), OrSetTag("A", 2), OrSetTag("A-new", 1)),
                stored.additions.map { it.tag }.toSet())
            assertEquals(setOf("kept-on-B", "new-after-recovery"), a.view().activeIncidents)
            assertEquals(a.view(), b.view())
            assertEquals(stored, b.db.state().snapshots.single { it.teamId == teamId }.state)
        }
    }

    private fun ActiveActiveStand.ReplicaNode.checkpoint(
        step: Int,
        expected: Expected?,
        journal: Set<StoredCommand>,
    ): String {
        val stored = db.state()
        assertEquals(journal, stored.journal, "$id, шаг $step, журнал")
        if (expected == null) {
            request("GET", "/teams/$teamId", expect = 404)
            request("GET", "/teams/$teamId/snapshot", expect = 404)
            assertEquals(emptyList(), stored.teams)
            assertEquals(emptyList(), stored.snapshots)
            return "| $step | $id | 0 / 0 | — | — | — | 0 | — |"
        }
        val view = TeamView(teamId, TEAM_NAME, expected.visible)
        val snapshot = OrSetSnapshot(expected.additions.map { OrSetAddition("email-outage", it) }.toSet(), expected.removed)
        assertEquals(view, view(), "$id, шаг $step, HTTP")
        assertEquals(listOf(view), stored.teams, "$id, шаг $step, team")
        assertEquals(listOf(StoredSnapshot("team", teamId, "active_incidents", snapshot)), stored.snapshots,
            "$id, шаг $step, CRDT")
        val body = export()
        assertEquals(TeamSnapshot(teamId, TEAM_NAME, snapshot), TeamSnapshotJson.decode(body), "$id, шаг $step, снимок")
        val bytes = body.toByteArray(Charsets.UTF_8).size
        val visible = stored.teams.single().activeIncidents
        val additions = stored.snapshots.single().state.additions.map { it.tag }.toSet()
        val removed = stored.snapshots.single().state.removedTags
        return "| $step | $id | ${stored.teams.size} / ${stored.snapshots.size} | " +
            "${visible.joinToString().ifEmpty { "∅" }} (${visible.size}) | ${additions.printTags()} (${additions.size}) | " +
            "${removed.printTags()} (${removed.size}) | ${stored.journal.size} | $bytes |"
    }

    private fun Set<OrSetTag>.printTags(): String = sortedBy { it.replicaId }
        .joinToString { "${it.replicaId}:${it.counter}" }.ifEmpty { "∅" }

    private fun ActiveActiveStand.ReplicaNode.createTeam(operationId: UUID, expected: String = "APPLIED") {
        assertEquals(expected, json(request("POST", "/teams", createPayload(operationId))).string("result"))
    }

    private fun createPayload(operationId: UUID, name: String = TEAM_NAME): String =
        """{"id":"$teamId","operationId":"$operationId","name":"$name","incidentId":"email-outage"}"""

    private fun ActiveActiveStand.ReplicaNode.incident(action: String, operationId: UUID, expected: String = "APPLIED") {
        assertEquals(expected, json(request("POST", "/teams/$teamId/$action",
            """{"operationId":"$operationId","incidentId":"email-outage"}""")).string("result"))
    }

    private fun ActiveActiveStand.ReplicaNode.sendCycle() {
        assertEquals("1", json(request("POST", "/sync/run"))["sent"].toString())
    }

    private fun ActiveActiveStand.ReplicaNode.automatic(): Boolean =
        json(request("GET", "/sync"))["automatic"].toString().toBooleanStrict()

    private fun ActiveActiveStand.ReplicaNode.tags(): Set<OrSetTag> =
        TeamSnapshotJson.decode(export()).activeIncidents.additions.map { it.tag }.toSet()

    private data class Expected(val additions: Set<OrSetTag>, val removed: Set<OrSetTag>, val visible: Set<String>)
}
