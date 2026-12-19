package io.github.radonious.replicanto.postgres

import com.sun.net.httpserver.HttpServer
import io.github.radonious.replicanto.sync.CrdtSyncCodecs
import io.github.radonious.replicanto.sync.HttpSyncHandler
import io.github.radonious.replicanto.sync.HttpSyncTransport
import io.github.radonious.replicanto.sync.PeerSync
import io.github.radonious.replicanto.sync.SyncObjectId
import io.github.radonious.replicanto.sync.SyncResult
import io.github.radonious.replicanto.sync.SyncTransport
import io.github.radonious.replicanto.sync.SyncPeerCatalog
import io.github.radonious.replicanto.sync.SyncCoordinator
import io.github.radonious.replicanto.sync.SyncPeer
import jakarta.persistence.EntityManager
import jakarta.persistence.EntityManagerFactory
import jakarta.persistence.Persistence
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import liquibase.Contexts
import liquibase.LabelExpression
import liquibase.Liquibase
import liquibase.database.DatabaseFactory
import liquibase.database.jvm.JdbcConnection
import liquibase.resource.ClassLoaderResourceAccessor
import org.flywaydb.core.Flyway
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.time.Duration
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PeerSyncPostgresTest {
    private val url = System.getenv("REPLICANTO_JDBC_URL") ?: "jdbc:postgresql://127.0.0.1:55433/replicanto"
    private val user = System.getenv("REPLICANTO_JDBC_USER") ?: "replicanto"
    private val password = System.getenv("REPLICANTO_JDBC_PASSWORD") ?: "replicanto_local"
    private val teamId = UUID.randomUUID()
    private val target = SyncObjectId("team", teamId.toString())

    @Test
    fun exchangesThroughHttpAndBothMigrationRunnersAfterRestartAndLostReceipt() {
        withSchemas { a, b ->
            HttpClient.newHttpClient().use { client ->
                a.open().use { factoryA ->
                    b.open().use { factoryB ->
                        val sender = a.peer("A", factoryA)
                        val receiver = b.peer("B", factoryB)
                        factoryA.runInTransaction {
                            HibernateIncidentAdapter(it, "A").create(teamId, UUID.randomUUID(), "Дежурная команда", "x")
                        }
                        serve(receiver, client, "A") { network ->
                            assertFailsWith<IOException> {
                                sender.exchange("B", target) { request ->
                                    network.send(request)
                                    throw IOException("Подтверждение потеряно.")
                                }
                            }
                            assertEquals(setOf("x"), factoryB.incidents("B"))
                            assertEquals(SyncResult.FULL, sender.exchange("B", target, network))
                            assertEquals(SyncResult.DELTA, sender.exchange("B", target, network))
                        }
                    }
                }

                a.migrateFlyway()
                b.migrateLiquibase()

                a.open().use { factoryA ->
                    b.open().use { factoryB ->
                        val sender = a.peer("A", factoryA)
                        val receiver = b.peer("B", factoryB)
                        factoryA.runInTransaction { HibernateIncidentAdapter(it, "A").close(teamId, UUID.randomUUID(), "x") }
                        serve(receiver, client, "A") { network ->
                            assertEquals(SyncResult.DELTA, sender.exchange("B", target, network))
                            assertEquals(emptySet(), factoryB.incidents("B"))
                            b.execute("UPDATE ${b.name}.replicanto_sync_peer SET received_revision = NULL")
                            factoryA.runInTransaction {
                                HibernateIncidentAdapter(it, "A").activate(teamId, UUID.randomUUID(), "y")
                            }
                            assertEquals(SyncResult.FULL, sender.exchange("B", target, network))
                            assertEquals(setOf("y"), factoryB.incidents("B"))
                        }
                        serve(sender, client, "B") { network ->
                            assertEquals(SyncResult.FULL, receiver.exchange("A", target, network))
                            assertEquals(setOf("y"), factoryA.incidents("A"))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun coordinatorDiscoversCommittedHibernateEntitiesAndTheirChanges() {
        withSchemas { a, b ->
            a.open().use { factoryA ->
                b.open().use { factoryB ->
                    val sender = a.peer("A", factoryA)
                    val receiver = b.peer("B", factoryB)
                    val catalog = HibernateSyncObjectCatalog(factoryA, "A", entityTypes = setOf("team"), schema = a.name)
                    val before = catalog.objects().toSet()
                    assertTrue(target !in before)
                    val firstDelivery = CountDownLatch(1)
                    val secondDelivery = CountDownLatch(1)
                    val peer = SyncPeer("B", SyncTransport { request ->
                        receiver.receive(request).also {
                            if (request.objectId == target && factoryB.incidents("B") == setOf("x")) firstDelivery.countDown()
                            if (request.objectId == target && factoryB.incidents("B") == setOf("x", "y")) secondDelivery.countDown()
                        }
                    })
                    val coordinator = SyncCoordinator(sender, SyncPeerCatalog { listOf(peer) }, catalog)
                    coordinator.use {
                        coordinator.start()
                        factoryA.runInTransaction {
                            HibernateIncidentAdapter(it, "A").create(teamId, UUID.randomUUID(), "Дежурная команда", "x")
                        }
                        assertEquals(before + target, catalog.objects().toSet())
                        coordinator.signalChange()
                        assertTrue(firstDelivery.await(10, TimeUnit.SECONDS))
                        factoryA.runInTransaction { HibernateIncidentAdapter(it, "A").activate(teamId, UUID.randomUUID(), "y") }
                        coordinator.signalChange()
                        assertTrue(secondDelivery.await(10, TimeUnit.SECONDS))
                        assertEquals(setOf("x", "y"), factoryB.incidents("B"))
                    }
                    assertTrue(coordinator.awaitTermination(Duration.ofSeconds(10)))
                }
            }
        }
    }

    @Test
    fun rollsBackTheJpaProjectionAndReceiptTogetherAndRejectsAnUnauthorizedSender() {
        withSchemas { a, b ->
            a.open().use { factoryA ->
                b.open().use { factoryB ->
                    HttpClient.newHttpClient().use { client ->
                        val sender = a.peer("A", factoryA)
                        factoryA.runInTransaction {
                            HibernateIncidentAdapter(it, "A").create(teamId, UUID.randomUUID(), "Дежурная команда", "x")
                        }
                        val mapping = binding("B")
                        val fault = object : HibernateSyncProjection by mapping {
                            override fun save(manager: EntityManager, objectId: SyncObjectId, snapshot: ByteArray) {
                                mapping.save(manager, objectId, snapshot)
                                manager.flush()
                                error("Принудительный откат.")
                            }
                        }
                        val failing = PeerSync("B", HibernatePeerSyncStore(factoryB, b.name, fault), mapOf(target.type to mapping))
                        serve(failing, client, "A") { network ->
                            assertFailsWith<IOException> { sender.exchange("B", target, network) }
                            assertNull(factoryB.incidents("B"))
                            val progress = HibernatePeerSyncStore(factoryB, b.name, fault)
                            assertNull(progress.transaction("B", target) { it.received("A") })
                        }
                        val receiver = b.peer("B", factoryB)
                        serve(receiver, client, "another-peer") { network ->
                            assertFailsWith<IOException> { sender.exchange("B", target, network) }
                            assertNull(factoryB.incidents("B"))
                        }
                        serve(receiver, client, "A") { network ->
                            assertEquals(SyncResult.FULL, sender.exchange("B", target, network))
                            assertEquals(setOf("x"), factoryB.incidents("B"))
                        }
                    }
                }
            }
        }
    }

    private fun EntityManagerFactory.incidents(replicaId: String): Set<String>? =
        callInTransaction { HibernateIncidentAdapter(it, replicaId).read(teamId)?.activeIncidents }

    private fun serve(
        receiver: PeerSync,
        client: HttpClient,
        allowedSender: String,
        exchange: (SyncTransport) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val route = "/peer-sync"
        server.createContext(route, HttpSyncHandler(receiver) { _, sender, objectId ->
            sender == allowedSender && objectId == target
        })
        try {
            server.start()
            exchange(HttpSyncTransport(URI("http://127.0.0.1:${server.address.port}$route"), client))
        } finally {
            server.stop(0)
        }
    }

    private fun withSchemas(work: (Schema, Schema) -> Unit) {
        val a = Schema()
        val b = Schema()
        try {
            a.applyFlyway()
            b.applyLiquibase()
            work(a, b)
        } finally {
            a.execute("DROP SCHEMA IF EXISTS ${a.name} CASCADE")
            b.execute("DROP SCHEMA IF EXISTS ${b.name} CASCADE")
        }
    }

    private inner class Schema {
        val name = "peer_sync_" + UUID.randomUUID().toString().replace("-", "")
        private val priorTeam = UUID.randomUUID()
        private val priorOperation = UUID.randomUUID()
        private lateinit var priorSnapshot: TeamSnapshot

        fun open(): EntityManagerFactory = Persistence.createEntityManagerFactory(
            "replicanto-postgres",
            mapOf(
                "jakarta.persistence.jdbc.url" to url,
                "jakarta.persistence.jdbc.user" to user,
                "jakarta.persistence.jdbc.password" to password,
                "hibernate.default_schema" to name,
                "hibernate.hbm2ddl.auto" to "validate",
                "hibernate.connection.isolation" to Connection.TRANSACTION_READ_COMMITTED,
            ),
        )

        fun peer(id: String, factory: EntityManagerFactory): PeerSync {
            val mapping = binding(id)
            return PeerSync(id, HibernatePeerSyncStore(factory, name, mapping), mapOf(target.type to mapping))
        }

        fun applyFlyway() {
            execute("CREATE SCHEMA $name")
            execute("CREATE TABLE $name.app_already_present (id integer PRIMARY KEY)")
            execute("INSERT INTO $name.app_already_present VALUES (1)")
            flyway().baselineVersion("0").load().baseline()
            assertEquals(1, flyway().target("1").load().migrate().migrationsExecuted)
            insertPriorState()
            assertEquals(1, flyway().load().migrate().migrationsExecuted)
            migrateFlyway()
            assertPriorState()
            assertEquals(1, read("SELECT id FROM $name.app_already_present") { it.getInt(1) })
        }

        fun migrateFlyway() {
            assertEquals(0, flyway().load().migrate().migrationsExecuted)
        }

        private fun flyway() = Flyway.configure().dataSource(url, user, password).schemas(name)
            .locations("classpath:db/replicanto").table("replicanto_flyway_history")

        fun applyLiquibase() {
            execute("CREATE SCHEMA $name")
            withLiquibase { it.update(1, Contexts(), LabelExpression()) }
            insertPriorState()
            migrateLiquibase()
            execute("INSERT INTO $name.app_migration_marker VALUES (1)")
            migrateLiquibase()
            assertPriorState()
            assertEquals(1, read("SELECT id FROM $name.app_migration_marker") { it.getInt(1) })
        }

        fun migrateLiquibase() = withLiquibase { it.update(Contexts(), LabelExpression()) }

        private fun withLiquibase(action: (Liquibase) -> Unit) {
            DriverManager.getConnection(url, user, password).use { connection ->
                connection.schema = name
                val database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(JdbcConnection(connection))
                database.defaultSchemaName = name
                Liquibase("db/application-upgrade-changelog.xml", ClassLoaderResourceAccessor(), database).use(action)
            }
        }

        private fun insertPriorState() {
            createAppTables()
            execute("INSERT INTO $name.replicanto_replica_identity (replica_id) VALUES ('before-upgrade')")
            open().use { factory ->
                priorSnapshot = factory.callInTransaction { manager ->
                    val adapter = HibernateIncidentAdapter(manager, "before-upgrade")
                    assertEquals(CommandResult.APPLIED, adapter.create(priorTeam, priorOperation, "До обновления", "existing"))
                    manager.flush()
                    checkNotNull(adapter.exportSnapshot(priorTeam))
                }
            }
        }

        private fun assertPriorState() {
            assertEquals("before-upgrade", read("SELECT replica_id FROM $name.replicanto_replica_identity") { it.getString(1) })
            open().use { factory ->
                factory.runInTransaction { manager ->
                    val adapter = HibernateIncidentAdapter(manager, "before-upgrade")
                    assertEquals(priorSnapshot, adapter.exportSnapshot(priorTeam))
                    assertEquals(setOf("existing"), adapter.read(priorTeam)?.activeIncidents)
                    assertEquals(CommandResult.ALREADY_APPLIED,
                        adapter.create(priorTeam, priorOperation, "До обновления", "existing"))
                }
            }
        }

        private fun <T> read(sql: String, value: (java.sql.ResultSet) -> T): T =
            DriverManager.getConnection(url, user, password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery(sql).use { row ->
                        check(row.next())
                        value(row)
                    }
                }
            }

        private fun createAppTables() {
            execute(
                """
                CREATE TABLE $name.team (id uuid PRIMARY KEY, name text NOT NULL, active_incidents jsonb NOT NULL);
                CREATE TRIGGER team_replicanto_registration AFTER INSERT OR UPDATE OF id OR DELETE ON $name.team
                FOR EACH ROW EXECUTE FUNCTION $name.replicanto_register_entity('team');
                """.trimIndent(),
            )
        }

        fun execute(sql: String) {
            DriverManager.getConnection(url, user, password).use { connection ->
                connection.createStatement().use { it.execute(sql) }
            }
        }
    }
}

private fun binding(replicaId: String): HibernateAnnotatedSync<Team> {
    val mapping = JpaReplicatedEntity("team", Team::class.java, Team::id,
        { team -> """{"name":${Json.encodeToString(team.name)}}""" },
        { id, json -> Team(id, Json.decodeFromString<Map<String, String>>(json).getValue("name"), "[]") },
        "team", "team_pkey",
    )
    val field = JpaOrSetField.forStrings(mapping, "active_incidents",
        { Json.decodeFromString<Set<String>>(it.activeIncidents) },
        { team, contents -> team.activeIncidents = Json.encodeToString(contents) },
    )
    return HibernateAnnotatedSync(replicaId, mapping, listOf(field), mapOf("active_incidents" to CrdtSyncCodecs.orSet(String.serializer())))
}
