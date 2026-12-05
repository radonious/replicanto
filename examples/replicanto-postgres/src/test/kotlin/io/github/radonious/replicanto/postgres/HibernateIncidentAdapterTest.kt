package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetAddition
import io.github.radonious.replicanto.OrSetSnapshot
import io.github.radonious.replicanto.OrSetSnapshotJson
import io.github.radonious.replicanto.OrSetTag
import jakarta.persistence.EntityManager
import jakarta.persistence.EntityManagerFactory
import jakarta.persistence.Persistence
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.flywaydb.core.Flyway
import org.hibernate.Session
import org.hibernate.resource.jdbc.spi.StatementInspector
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class HibernateIncidentAdapterTest {
    private val url = System.getenv("REPLICANTO_JDBC_URL") ?: "jdbc:postgresql://127.0.0.1:55432/replicanto"
    private val user = System.getenv("REPLICANTO_JDBC_USER") ?: "replicanto"
    private val password = System.getenv("REPLICANTO_JDBC_PASSWORD") ?: "replicanto_local"
    private val testSchema = "replicanto_test_" + UUID.randomUUID().toString().replace("-", "")
    private val teamId = UUID.fromString("00000000-0000-4000-8000-000000000042")
    private val addId = UUID.fromString("00000000-0000-4000-8000-000000000043")
    private val closeId = UUID.fromString("00000000-0000-4000-8000-000000000044")
    private val teamName = "Дежурная команда"
    private val snapshots = OrSetSnapshotJson(String.serializer())
    private val tag = OrSetTag("A", 1)
    private val additions = setOf(OrSetAddition("email-outage", tag))
    private val addRow = Operation(addId, teamId, "activate", Json.parseToJsonElement("""{"incidentId":"email-outage"}"""))
    private val closeRow = addRow.copy(id = closeId, command = "close")

    @Test
    fun migratesSnapshotsAndKeepsAlreadyAppliedOperationsFromV2() {
        val before = OrSetSnapshot(additions, emptySet())
        withDatabase(beforeMigration = {
            Flyway.configure().dataSource(url, user, password).schemas(testSchema).target("2").load().migrate()
            connect().use { connection ->
                connection.prepareStatement("insert into $testSchema.team values (?, ?, cast(? as jsonb))").use {
                    it.setObject(1, teamId)
                    it.setString(2, teamName)
                    it.setString(3, """["email-outage"]""")
                    it.executeUpdate()
                }
                connection.prepareStatement(
                    "insert into $testSchema.replicanto_crdt_state values ('team', ?, 'active_incidents', cast(? as jsonb))",
                ).use {
                    it.setObject(1, teamId)
                    it.setString(2, snapshots.encode(before))
                    it.executeUpdate()
                }
                connection.prepareStatement(
                    "insert into $testSchema.replicanto_applied_operation values (?, ?, 'activate', cast(? as jsonb))",
                ).use {
                    it.setObject(1, addId)
                    it.setObject(2, teamId)
                    it.setString(3, addRow.params.toString())
                    it.executeUpdate()
                }
            }
        }) { factory, _ ->
            factory.inTransaction { manager ->
                val adapter = HibernateIncidentAdapter(manager, "A")
                assertEquals(TeamSnapshot(teamId, teamName, before), adapter.exportSnapshot(teamId))
                assertEquals(CommandResult.ALREADY_APPLIED, adapter.activate(teamId, addId, "email-outage"))
            }
            assertStored(before, setOf("email-outage"), setOf(addRow))
            connect().use { connection ->
                assertEquals(
                    listOf("team" to "active_incidents"),
                    connection.rows("replicanto_applied_operation", "entity_type, field_id") {
                        getString(1) to getString(2)
                    },
                )
                val failure = assertFailsWith<SQLException> {
                    connection.createStatement().use { it.executeUpdate("delete from $testSchema.team") }
                }
                assertEquals("23503", failure.sqlState)
            }
            val nextId = UUID(0, 45)
            factory.inTransaction { manager ->
                assertEquals(CommandResult.APPLIED, HibernateIncidentAdapter(manager, "A").activate(teamId, nextId, "I99"))
            }
            val after = before.copy(additions = additions + OrSetAddition("I99", OrSetTag("A", 2)))
            val next = addRow.copy(id = nextId, params = Json.parseToJsonElement("""{"incidentId":"I99"}"""))
            assertStored(after, setOf("email-outage", "I99"), setOf(addRow, next))
        }
    }

    @Test
    fun reusingOperationIdForAnotherFieldReportsMismatch() = withDatabase { factory, _ ->
        factory.inTransaction { manager ->
            val mapping = JpaReplicatedEntity("team", Team::class.java, Team::id, { """{"name":"test"}""" },
                { id, _ -> Team(id, "test", "[]") }, "team", "team_pkey")
            val original = JpaOrSetField.forStrings(mapping, "active_incidents",
                { Json.decodeFromString<Set<String>>(it.activeIncidents) },
                { team, set -> team.activeIncidents = Json.encodeToString(set) })
            val other = JpaOrSetField.forStrings(mapping, "other", { emptySet() }, { _, _ -> })
            val adapter = HibernateOrSetAdapter(manager, "A", JpaOrSetRegistry(manager.metamodel, original, other))
            assertEquals(CommandResult.APPLIED, adapter.create(original, teamId, addId, """{"name":"test"}""", "email-outage"))
            assertFailsWith<OperationMismatchException> {
                adapter.create(other, teamId, addId, """{"name":"test"}""", "email-outage")
            }
            assertEquals(setOf("email-outage"), adapter.read(original, teamId))
            assertEquals(null, adapter.exportSnapshot(other, teamId))
        }
    }

    @Test
    fun writesVisibleStateSnapshotAndJournalAtomically() {
        withDatabase(scenario = ::runScenario)
    }

    @Test
    fun createsRollsBackAndRecognizesRepeatFromJava() = withDatabase { factory, _ ->
        val createRow = Operation(addId, teamId, "create", Json.parseToJsonElement(
            """{"name":"Дежурная команда","incidentId":"email-outage"}""",
        ))
        factory.inTransaction(rollback = true) { manager ->
            assertEquals(CommandResult.APPLIED, HibernateIncidentAdapter(manager, "A").create(teamId, addId, teamName, "email-outage"))
            manager.flush()
        }
        connect().use { connection ->
            for (table in listOf("team", "replicanto_crdt_state", "replicanto_applied_operation")) {
                assertEquals(listOf(0), connection.rows(table, "count(*)") { getInt(1) })
            }
        }
        factory.inTransaction { manager ->
            JavaIncidentAdapterProbe.createAndRepeat(manager, teamId, addId, teamName)
        }
        assertFailsWith<TeamConflictException> {
            factory.inTransaction { manager ->
                HibernateIncidentAdapter(manager, "A").create(teamId, closeId, "Другая команда", "email-outage")
            }
        }
        assertStored(OrSetSnapshot(additions, emptySet()), setOf("email-outage"), setOf(createRow))
    }

    @Test
    fun importsAndExportsFullStateWithoutJournalingAndRejectsDifferentName() = withDatabase { factory, _ ->
        val incoming = TeamSnapshot(teamId, teamName, OrSetSnapshot(additions, setOf(tag)))
        factory.inTransaction { manager ->
            HibernateIncidentAdapter(manager, "B").importSnapshot(incoming)
        }
        factory.inTransaction { manager ->
            val adapter = HibernateIncidentAdapter(manager, "B")
            assertEquals(TeamView(teamId, teamName, emptySet()), adapter.read(teamId))
            assertEquals(incoming, adapter.exportSnapshot(teamId))
            adapter.importSnapshot(incoming)
        }
        assertFailsWith<TeamConflictException> {
            factory.inTransaction { manager ->
                HibernateIncidentAdapter(manager, "B").importSnapshot(incoming.copy(name = "Другая команда"))
            }
        }
        assertStored(incoming.activeIncidents, emptySet(), emptySet())
    }

    @Test
    fun concurrentFirstDeliveriesRetryInFreshTransactionAndPreserveBothAdditions() = withDatabase { factory, _ ->
        val incoming = TeamSnapshot(teamId, teamName, OrSetSnapshot(additions, emptySet()))
        val other = OrSetAddition("I99", OrSetTag("B", 1))
        val competing = incoming.copy(activeIncidents = OrSetSnapshot(setOf(other), emptySet()))
        val pid = CompletableFuture<Int>()
        val attempts = AtomicInteger()
        val managers = mutableListOf<EntityManager>()

        Executors.newSingleThreadExecutor().use { executor ->
            val second = factory.createEntityManager().use { first ->
                first.transaction.begin()
                try {
                    HibernateIncidentAdapter(first, "C").importSnapshot(incoming)
                    val task = executor.submit {
                        factory.committedTransaction(retryInsert = true) { manager ->
                            managers.add(manager)
                            val backend = setLockTimeoutAndReadPid(manager)
                            if (attempts.incrementAndGet() == 1) pid.complete(backend)
                            HibernateIncidentAdapter(manager, "C").importSnapshot(competing)
                        }
                    }
                    awaitLock(pid.get(5, TimeUnit.SECONDS), "transactionid")
                    first.transaction.commit()
                    task
                } finally {
                    if (first.transaction.isActive) first.transaction.rollback()
                }
            }
            second.get(10, TimeUnit.SECONDS)
        }
        assertEquals(2, attempts.get())
        assertTrue(managers[0] !== managers[1])
        assertStored(OrSetSnapshot(additions + other, emptySet()), setOf("email-outage", "I99"), emptySet())
    }

    @Test
    fun incomingMergeWaitsForLocalCommandAndKeepsBothTags() = withDatabase { factory, _ ->
        seed(factory, teamId)
        val other = OrSetAddition("email-outage", OrSetTag("B", 1))
        val incoming = TeamSnapshot(teamId, teamName, OrSetSnapshot(setOf(other), emptySet()))
        val pid = CompletableFuture<Int>()

        Executors.newSingleThreadExecutor().use { executor ->
            val second = factory.createEntityManager().use { first ->
                first.transaction.begin()
                try {
                    assertEquals(CommandResult.APPLIED, HibernateIncidentAdapter(first, "A").activate(teamId, addId, "email-outage"))
                    val task = executor.submit {
                        factory.committedTransaction { manager ->
                            pid.complete(setLockTimeoutAndReadPid(manager))
                            HibernateIncidentAdapter(manager, "A").importSnapshot(incoming)
                        }
                    }
                    awaitLock(pid.get(5, TimeUnit.SECONDS), "transactionid")
                    first.transaction.commit()
                    task
                } finally {
                    if (first.transaction.isActive) first.transaction.rollback()
                }
            }
            second.get(10, TimeUnit.SECONDS)
        }
        assertStored(OrSetSnapshot(additions + other, emptySet()), setOf("email-outage"), setOf(addRow))
    }

    @Test
    fun preloadedTeamAndSnapshotAreUpdatedAfterConcurrentActivation() = withDatabase { factory, _ ->
        seed(factory, teamId)
        factory.inTransaction { first ->
            val team = first.find(Team::class.java, teamId)
            val state = first.find(CrdtState::class.java, CrdtFieldId.activeIncidents(teamId))
            assertEquals("[]", team.activeIncidents)
            assertEquals(OrSetSnapshot(emptySet(), emptySet()), snapshots.decode(state.snapshot))

            factory.inTransaction { second ->
                HibernateIncidentAdapter(second, "A").activate(teamId, addId, "email-outage")
                second.createNativeQuery("update $testSchema.team set name = 'Ночная команда'").executeUpdate()
            }

            assertEquals(CommandResult.APPLIED, HibernateIncidentAdapter(first, "A").close(teamId, closeId, "email-outage"))
        }

        connect().use { connection ->
            assertStored(
                OrSetSnapshot(additions, setOf(tag)), emptySet(), setOf(addRow, closeRow), connection, "Ночная команда",
            )
        }
    }

    @Test
    fun sequentialCommandsPreserveChangesAndRecognizeLocalRepeats() = withDatabase { factory, _ ->
        seed(factory, teamId)
        factory.inTransaction { manager ->
            assertEquals(CommandResult.APPLIED, HibernateIncidentAdapter(manager, "A").activate(teamId, addId, "email-outage"))
            val adapter = HibernateIncidentAdapter(manager, "A")
            assertEquals(CommandResult.ALREADY_APPLIED, adapter.activate(teamId, addId, "email-outage"))
            assertFailsWith<OperationMismatchException> { adapter.activate(teamId, addId, "I99") }
            assertEquals(CommandResult.APPLIED, adapter.close(teamId, closeId, "email-outage"))
        }
        assertStored(OrSetSnapshot(additions, setOf(tag)), emptySet(), setOf(addRow, closeRow))
    }

    @Test
    fun concurrentOperationIdMismatchAcrossTeamsHasDomainError() = withDatabase { factory, _ ->
        val other = UUID.randomUUID()
        seed(factory, teamId)
        seed(factory, other)
        val secondPid = CompletableFuture<Int>()

        Executors.newSingleThreadExecutor().use { executor ->
            val second = factory.createEntityManager().use { first ->
                first.transaction.begin()
                try {
                    assertEquals(CommandResult.APPLIED, HibernateIncidentAdapter(first, "A").activate(teamId, addId, "email-outage"))
                    val result = executor.submit<OperationMismatchException> {
                        assertFailsWith<OperationMismatchException> {
                            factory.inTransaction { manager ->
                                manager.createNativeQuery("set local lock_timeout = '10s'").executeUpdate()
                                val pid = manager.createNativeQuery("select pg_backend_pid()").singleResult as Number
                                secondPid.complete(pid.toInt())
                                HibernateIncidentAdapter(manager, "B").activate(other, addId, "I99")
                            }
                        }
                    }
                    awaitLock(secondPid.get(5, TimeUnit.SECONDS), "advisory")
                    first.transaction.commit()
                    result
                } finally {
                    if (first.transaction.isActive) first.transaction.rollback()
                }
            }
            second.get(5, TimeUnit.SECONDS)
        }

        connect().use { connection ->
            assertEquals(
                mapOf(teamId to setOf("email-outage"), other to emptySet()),
                connection.rows("team", "id, active_incidents") {
                    getObject(1, UUID::class.java) to Json.decodeFromString<Set<String>>(getString(2))
                }.toMap(),
            )
            assertEquals(
                mapOf(teamId to OrSetSnapshot(additions, emptySet()), other to OrSetSnapshot(emptySet(), emptySet())),
                connection.rows("replicanto_crdt_state", "entity_id, snapshot") {
                    getObject(1, UUID::class.java) to snapshots.decode(getString(2))
                }.toMap(),
            )
            assertEquals(listOf(addId to teamId), connection.rows("replicanto_applied_operation", "operation_id, entity_id") {
                getObject(1, UUID::class.java) to getObject(2, UUID::class.java)
            })
        }
    }

    private fun setLockTimeoutAndReadPid(manager: EntityManager): Int {
        manager.createNativeQuery("set local lock_timeout = '10s'").executeUpdate()
        return (manager.createNativeQuery("select pg_backend_pid()").singleResult as Number).toInt()
    }

    private fun awaitLock(pid: Int, lockType: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        connect().use { connection ->
            connection.prepareStatement(
                "select 1 from pg_locks where pid = ? and locktype = ? and not granted",
            ).use { statement ->
                statement.setInt(1, pid)
                statement.setString(2, lockType)
                while (System.nanoTime() < deadline) {
                    if (statement.executeQuery().use { it.next() }) return
                    Thread.sleep(10)
                }
            }
        }
        error("Вторая транзакция не перешла в ожидание блокировки $lockType.")
    }

    private fun seed(factory: EntityManagerFactory, id: UUID) = factory.inTransaction { manager ->
        manager.persist(Team(id, teamName, "[]"))
        val snapshot = snapshots.encode(OrSetSnapshot(emptySet(), emptySet()))
        manager.persist(CrdtState(CrdtFieldId.activeIncidents(id), snapshot))
    }

    private fun withDatabase(
        beforeMigration: () -> Unit = {},
        scenario: (EntityManagerFactory, MutableList<String>) -> Unit,
    ) {
        val statements = Collections.synchronizedList(mutableListOf<String>())
        connect().use { connection ->
            connection.createStatement().use { it.execute("create schema $testSchema") }
        }
        try {
            beforeMigration()
            Flyway.configure()
                .dataSource(url, user, password)
                .schemas(testSchema)
                .load()
                .migrate()

            Persistence.createEntityManagerFactory(
                "replicanto-postgres",
                mapOf(
                    "jakarta.persistence.jdbc.url" to url,
                    "jakarta.persistence.jdbc.user" to user,
                    "jakarta.persistence.jdbc.password" to password,
                    "hibernate.default_schema" to testSchema,
                    "hibernate.hbm2ddl.auto" to "validate",
                    "hibernate.session_factory.statement_inspector" to StatementInspector { sql ->
                        statements.add(sql.lowercase())
                        sql
                    },
                ),
            ).use { factory ->
                scenario(factory, statements)
            }
        } finally {
            connect().use { connection ->
                connection.createStatement().use { it.execute("drop schema $testSchema cascade") }
            }
        }
    }

    private fun runScenario(factory: EntityManagerFactory, statements: MutableList<String>) {
        val empty = OrSetSnapshot<String>(emptySet(), emptySet())
        val active = OrSetSnapshot(additions, emptySet())
        val closed = OrSetSnapshot(additions, setOf(tag))
        seed(factory, teamId)
        assertStored(empty, emptySet(), emptySet())

        statements.clear()
        factory.inTransaction { manager ->
            val adapter = HibernateIncidentAdapter(manager, "A")
            assertEquals(CommandResult.APPLIED, adapter.activate(teamId, addId, "email-outage"))
            manager.flush()
        }
        val lock = statements.indexOfFirst {
            "from $testSchema.team " in it && ("for update" in it || "for no key update" in it)
        }
        val stateRead = statements.indexOfFirst { it.startsWith("select ") && "from $testSchema.replicanto_crdt_state" in it }
        val firstWrite = statements.indexOfFirst { it.startsWith("insert ") || it.startsWith("update ") }
        assertTrue(lock >= 0 && stateRead > lock && firstWrite > stateRead, statements.joinToString("\n"))
        assertStored(active, setOf("email-outage"), setOf(addRow))

        factory.inTransaction(rollback = true) { manager ->
            val adapter = HibernateIncidentAdapter(manager, "A")
            assertEquals(CommandResult.APPLIED, adapter.close(teamId, closeId, "email-outage"))
            manager.flush()
            manager.unwrap(Session::class.java).doWork { connection ->
                assertStored(closed, emptySet(), setOf(addRow, closeRow), connection)
            }
        }
        assertStored(active, setOf("email-outage"), setOf(addRow))

        factory.inTransaction { manager ->
            assertEquals(CommandResult.APPLIED, HibernateIncidentAdapter(manager, "A").close(teamId, closeId, "email-outage"))
        }
        assertStored(closed, emptySet(), setOf(addRow, closeRow))

        factory.inTransaction { manager ->
            assertEquals(
                CommandResult.ALREADY_APPLIED,
                HibernateIncidentAdapter(manager, "A").activate(teamId, addId, "email-outage"),
            )
        }
        assertStored(closed, emptySet(), setOf(addRow, closeRow))

        assertFailsWith<OperationMismatchException> {
            factory.inTransaction { manager ->
                HibernateIncidentAdapter(manager, "A").activate(teamId, addId, "I99")
            }
        }
        assertStored(closed, emptySet(), setOf(addRow, closeRow))
    }

    private fun assertStored(snapshot: OrSetSnapshot<String>, visible: Set<String>, operations: Set<Operation>) {
        connect().use { assertStored(snapshot, visible, operations, it) }
    }

    private fun assertStored(
        snapshot: OrSetSnapshot<String>,
        visible: Set<String>,
        operations: Set<Operation>,
        connection: Connection,
        expectedTeamName: String = teamName,
    ) {
        val teams = connection.rows("team", "id, name, active_incidents") {
            Triple(getObject("id", UUID::class.java), getString("name"), Json.decodeFromString<Set<String>>(getString(3)))
        }
        assertEquals(listOf(Triple(teamId, expectedTeamName, visible)), teams)

        val states = connection.rows("replicanto_crdt_state", "entity_type, entity_id, field_id, snapshot") {
            CrdtFieldId(getString(1), getObject(2, UUID::class.java), getString(3)) to snapshots.decode(getString(4))
        }
        assertEquals(listOf(CrdtFieldId.activeIncidents(teamId) to snapshot), states)
        val restored = OrSet<String>("A")
        restored.merge(states.single().second)
        assertEquals(teams.single().third, restored.read())

        val journal = connection.rows("replicanto_applied_operation", "operation_id, entity_id, command_name, command_params") {
            Operation(
                getObject(1, UUID::class.java),
                getObject(2, UUID::class.java),
                getString(3),
                Json.parseToJsonElement(getString(4)),
            )
        }
        assertEquals(operations.size, journal.size)
        assertEquals(operations, journal.toSet())
    }

    private fun <T> Connection.rows(table: String, columns: String, read: ResultSet.() -> T): List<T> =
        createStatement().use { statement ->
            statement.executeQuery("select $columns from $testSchema.$table").use { rows ->
                buildList {
                    while (rows.next()) add(rows.read())
                }
            }
        }

    private fun connect(): Connection = DriverManager.getConnection(url, user, password)

    private fun EntityManagerFactory.inTransaction(rollback: Boolean = false, work: (EntityManager) -> Unit) {
        createEntityManager().use { manager ->
            val transaction = manager.transaction
            transaction.begin()
            try {
                work(manager)
                if (rollback) transaction.rollback() else transaction.commit()
            } finally {
                if (transaction.isActive) transaction.rollback()
            }
        }
    }

    private data class Operation(
        val id: UUID,
        val teamId: UUID,
        val command: String,
        val params: JsonElement,
    )
}
