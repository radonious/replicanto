package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetSnapshotJson
import kotlinx.serialization.builtins.serializer
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.flywaydb.core.Flyway
import org.hibernate.SessionFactory
import org.hibernate.annotations.DynamicUpdate
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.boot.MetadataSources
import org.hibernate.boot.registry.BootstrapServiceRegistryBuilder
import org.hibernate.boot.registry.StandardServiceRegistryBuilder
import org.hibernate.type.SqlTypes
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import kotlin.io.path.appendText
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.math.ceil
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

@Entity
@DynamicUpdate
@Table(name = "benchmark_team")
@ReplicatedEntity(type = "benchmark-team", table = "benchmark_team", primaryKeyConstraint = "benchmark_team_pkey")
internal class BenchmarkTeam(
    @Id val id: UUID,
    @Column(nullable = false) val name: String,
    @JdbcTypeCode(SqlTypes.JSON)
    @ReplicatedOrSet(id = "incidents")
    @Column(nullable = false) var incidents: MutableSet<String>,
)

internal enum class BaselineMode { PLAIN, OR_SET }
internal data class BaselineWrite(val add: Boolean, val element: String) {
    fun applyTo(values: MutableSet<String>) = if (add) values.add(element) else values.remove(element)
}

/** Последовательность эффективных правок с одинаковым исходным набором и порядком для обоих режимов. */
internal fun baselineWorkload(seed: Long, initial: Set<String>, count: Int): List<BaselineWrite> {
    require(initial.isNotEmpty() && count >= 0)
    val active = initial.toMutableList()
    val random = Random(seed)
    return List(count) { index ->
        if (index % 2 == 0) {
            BaselineWrite(true, "write-$index").also { active.add(it.element) }
        } else {
            BaselineWrite(false, active.removeAt(random.nextInt(active.size)))
        }
    }
}

internal data class BaselineSettings(val initialSize: Int, val warmup: Int, val writes: Int, val repeats: Int, val seed: Long) {
    init {
        require(initialSize > 0 && warmup >= 0 && writes > 0 && repeats > 0)
        Math.addExact(warmup, writes)
    }
}

internal data class BaselineStorage(val table: String, val bytes: Long, val rows: Long)
internal data class BaselineResult(val mode: BaselineMode, val latencies: List<Long>, val elapsedNanos: Long,
                                   val storage: List<BaselineStorage>, val visible: Set<String>)

internal fun percentile(samples: List<Long>, fraction: Double): Long {
    require(samples.isNotEmpty() && fraction > 0 && fraction <= 1)
    return samples.sorted()[ceil(samples.size * fraction).toInt() - 1]
}

/** Отдельная схема для одного режима. Сетевой транспорт не создаётся. */
internal class BaselineDatabase(private val mode: BaselineMode) : AutoCloseable {
    private val url = System.getenv("REPLICANTO_JDBC_URL") ?: System.getenv("REPLICANTO_JDBC_A_URL")
        ?: "jdbc:postgresql://127.0.0.1:55433/replicanto"
    private val user = System.getenv("REPLICANTO_JDBC_USER") ?: "replicanto"
    private val password = System.getenv("REPLICANTO_JDBC_PASSWORD") ?: "replicanto_local"
    private val schema = "baseline_" + UUID.randomUUID().toString().replace("-", "")
    private val teamId = UUID(0, 1)
    private val factory: SessionFactory

    init {
        try {
            if (mode == BaselineMode.OR_SET) {
                Flyway.configure().dataSource(url, user, password).schemas(schema)
                    .locations("classpath:db/replicanto").load().migrate()
            } else connect().use { connection ->
                connection.createStatement().use { it.execute("create schema $schema") }
            }
            connect().use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("create table $schema.benchmark_team (id uuid primary key, name text not null, incidents jsonb not null)")
                    if (mode == BaselineMode.OR_SET) statement.execute(
                        "create trigger benchmark_team_identity after insert or delete or update of id on $schema.benchmark_team " +
                            "for each row execute function $schema.replicanto_register_entity('benchmark-team')",
                    )
                }
            }
            val bootstrap = BootstrapServiceRegistryBuilder()
            if (mode == BaselineMode.OR_SET) bootstrap.applyIntegrator(AutomaticOrSet("A"))
            val registry = StandardServiceRegistryBuilder(bootstrap.build())
                .applySetting("jakarta.persistence.jdbc.url", url)
                .applySetting("jakarta.persistence.jdbc.user", user)
                .applySetting("jakarta.persistence.jdbc.password", password)
                .applySetting("hibernate.default_schema", schema)
                .applySetting("hibernate.hbm2ddl.auto", "validate")
                .applySetting("hibernate.connection.isolation", Connection.TRANSACTION_READ_COMMITTED).build()
            factory = try {
                MetadataSources(registry).addAnnotatedClass(BenchmarkTeam::class.java).buildMetadata().buildSessionFactory()
            } catch (failure: Exception) {
                StandardServiceRegistryBuilder.destroy(registry)
                throw failure
            }
        } catch (failure: Exception) {
            dropSchema()
            throw failure
        }
    }

    fun initialize(values: Set<String>) = factory.committedTransaction { manager ->
        manager.persist(BenchmarkTeam(teamId, "Benchmark", values.toMutableSet()))
    }

    fun write(operation: BaselineWrite, rollback: Boolean = false) = factory.committedTransaction { manager ->
        val team = checkNotNull(manager.find(BenchmarkTeam::class.java, teamId))
        check(operation.applyTo(team.incidents)) { "Операция должна изменять значение." }
        if (rollback) {
            manager.flush()
            error("Контрольный откат")
        }
    }

    fun visible(): Set<String> = factory.committedTransaction { manager ->
        checkNotNull(manager.find(BenchmarkTeam::class.java, teamId)).incidents.toSet()
    }

    fun snapshotVisible(): Set<String> = connect().use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("select snapshot from $schema.replicanto_crdt_state").use { rows ->
                check(rows.next())
                val snapshot = OrSetSnapshotJson(String.serializer()).decode(rows.getString(1))
                OrSet<String>("A").also { it.merge(snapshot) }.read()
            }
        }
    }

    fun storage(): List<BaselineStorage> = connect().use { connection ->
        val tables = connection.prepareStatement(
            "select c.relname, pg_total_relation_size(c.oid) from pg_class c join pg_namespace n on n.oid = c.relnamespace " +
                "where n.nspname = ? and c.relkind = 'r' order by c.relname",
        ).use { statement ->
            statement.setString(1, schema)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.getString(1) to rows.getLong(2)) }
            }
        }
        tables.map { (table, bytes) ->
            val count = connection.createStatement().use { statement ->
                statement.executeQuery("select count(*) from $schema.\"$table\"").use { rows -> rows.next(); rows.getLong(1) }
            }
            BaselineStorage(table, bytes, count)
        }
    }

    fun postgresVersion(): String = connect().use { connection -> connection.metaData.databaseProductVersion }
    private fun connect() = DriverManager.getConnection(url, user, password)
    private fun dropSchema() = connect().use { connection ->
        connection.createStatement().use { it.execute("drop schema if exists $schema cascade") }
    }

    override fun close() {
        try { factory.close() } finally { dropSchema() }
    }
}

internal fun runBaseline(settings: BaselineSettings, repeat: Int, mode: BaselineMode): BaselineResult {
    val initial = (0 until settings.initialSize).map { "initial-$it" }.toSet()
    val workload = baselineWorkload(settings.seed + repeat - 1, initial, settings.warmup + settings.writes)
    val expected = initial.toMutableSet().apply { workload.forEach { check(it.applyTo(this)) } }
    return BaselineDatabase(mode).use { database ->
        database.initialize(initial)
        workload.take(settings.warmup).forEach { database.write(it) }
        val latencies = ArrayList<Long>(settings.writes)
        val started = System.nanoTime()
        workload.drop(settings.warmup).forEach { operation ->
            val before = System.nanoTime()
            database.write(operation)
            latencies.add(System.nanoTime() - before)
        }
        val elapsed = System.nanoTime() - started
        val actual = database.visible()
        assertEquals(expected, actual, "Видимое состояние $mode")
        if (mode == BaselineMode.OR_SET) assertEquals(expected, database.snapshotVisible(), "Сохранённый снимок OR-Set")
        BaselineResult(mode, latencies, elapsed, database.storage(), actual)
    }
}

class SingleNodeBenchmark {
    @Test
    fun compareOrdinaryAndReplicatedWrites() {
        val settings = BaselineSettings(
            System.getProperty("replicanto.baseline.initial").toInt(),
            System.getProperty("replicanto.baseline.warmup").toInt(),
            System.getProperty("replicanto.baseline.writes").toInt(),
            System.getProperty("replicanto.baseline.repeats").toInt(),
            System.getProperty("replicanto.baseline.seed").toLong(),
        )
        val output = Path.of(System.getProperty("replicanto.test.evidence")).createDirectories()
        val revision = runCatching {
            val process = ProcessBuilder("git", "rev-parse", "HEAD").start()
            val hash = process.inputStream.bufferedReader().use { it.readText().trim() }
            if (process.waitFor() == 0) hash else "unknown"
        }.getOrDefault("unknown")
        val postgres = BaselineDatabase(BaselineMode.PLAIN).use { it.postgresVersion() }
        output.resolve("configuration.txt").writeText(
            "revision=$revision\ninitial=${settings.initialSize}\nwarmup=${settings.warmup}\nwrites=${settings.writes}\n" +
                "repeats=${settings.repeats}\nseed=${settings.seed}\njava=${System.getProperty("java.version")}\n" +
                "os=${System.getProperty("os.name")}\narch=${System.getProperty("os.arch")}\n" +
                "processors=${Runtime.getRuntime().availableProcessors()}\npostgres=$postgres\nhibernate=${org.hibernate.Version.getVersionString()}\n" +
                "replicanto=${System.getProperty("replicanto.baseline.version")}\n" +
                "transaction=READ_COMMITTED\nnetwork=off\nlatency_scope=entity_manager_transaction_commit\n",
        )
        val runs = output.resolve("runs.csv")
        val raw = output.resolve("latencies.csv")
        val storage = output.resolve("storage.csv")
        val states = output.resolve("states.csv")
        val operations = output.resolve("operations.csv")
        runs.writeText("repeat,seed,mode,writes,elapsed_ns,p50_ns,p95_ns,p99_ns,ops_per_second,business_bytes,service_bytes,migration_bytes,visible_count\n")
        raw.writeText("repeat,seed,mode,write_index,latency_ns\n")
        operations.writeText("repeat,seed,operation_index,phase,action,element\n")
        storage.writeText("repeat,seed,mode,table,bytes,rows\n")
        states.writeText("repeat,seed,mode,element\n")
        val initial = (0 until settings.initialSize).map { "initial-$it" }.toSet()
        for (repeat in 1..settings.repeats) {
            val workload = baselineWorkload(settings.seed + repeat - 1, initial, settings.warmup + settings.writes)
            operations.appendText(workload.mapIndexed { index, operation ->
                val phase = if (index < settings.warmup) "warmup" else "measured"
                val action = if (operation.add) "add" else "remove"
                "$repeat,${settings.seed + repeat - 1},${index + 1},$phase,$action,${operation.element}\n"
            }.joinToString(""))
            val modes = BaselineMode.entries.let { if (repeat % 2 == 1) it else it.reversed() }
            var expected: Set<String>? = null
            for (mode in modes) {
                val result = runBaseline(settings, repeat, mode)
                expected?.let { assertEquals(it, result.visible) }
                expected = result.visible
                val prefix = "$repeat,${settings.seed + repeat - 1},${mode.name.lowercase()}"
                val business = result.storage.single { it.table == "benchmark_team" }.bytes
                val service = result.storage.filter { it.table.startsWith("replicanto_") }.sumOf { it.bytes }
                val migrations = result.storage.filter { it.table == "flyway_schema_history" }.sumOf { it.bytes }
                runs.appendText((listOf(prefix, settings.writes, result.elapsedNanos) +
                    listOf(0.50, 0.95, 0.99).map { percentile(result.latencies, it) } +
                    listOf(settings.writes * 1e9 / result.elapsedNanos, business, service, migrations, result.visible.size))
                    .joinToString(",") + "\n")
                raw.appendText(result.latencies.mapIndexed { index, latency -> "$prefix,${index + 1},$latency\n" }.joinToString(""))
                storage.appendText(result.storage.joinToString("") { "$prefix,${it.table},${it.bytes},${it.rows}\n" })
                states.appendText(result.visible.sorted().joinToString("") { "$prefix,$it\n" })
            }
        }
    }
}
