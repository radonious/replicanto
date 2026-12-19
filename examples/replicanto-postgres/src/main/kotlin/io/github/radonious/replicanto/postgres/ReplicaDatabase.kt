package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.sync.PeerSync
import io.github.radonious.replicanto.sync.SyncObserver
import jakarta.persistence.EntityManager
import jakarta.persistence.EntityManagerFactory
import jakarta.persistence.Persistence
import org.flywaydb.core.Flyway
import java.sql.Connection
import java.sql.DriverManager

internal class ReplicaDatabase(private val config: ReplicaConfig) : AutoCloseable {
    private val factory: EntityManagerFactory

    init {
        Flyway.configure()
            .dataSource(config.jdbcUrl, config.jdbcUser, config.jdbcPassword)
            .schemas(config.schema)
            .load()
            .migrate()

        if (!config.legacyProtocol) {
            // Миграции приложения уже подготовили таблицы, эквивалентные V1 адаптера.
            Flyway.configure()
                .dataSource(config.jdbcUrl, config.jdbcUser, config.jdbcPassword)
                .schemas(config.schema)
                .locations("classpath:db/replicanto")
                .table("replicanto_adapter_history")
                .baselineVersion("1")
                .baselineOnMigrate(true)
                .load()
                .migrate()
        }

        factory = Persistence.createEntityManagerFactory(
            "replicanto-postgres",
            mapOf(
                "jakarta.persistence.jdbc.url" to config.jdbcUrl,
                "jakarta.persistence.jdbc.user" to config.jdbcUser,
                "jakarta.persistence.jdbc.password" to config.jdbcPassword,
                "hibernate.default_schema" to config.schema,
                "hibernate.hbm2ddl.auto" to "validate",
                "hibernate.connection.isolation" to Connection.TRANSACTION_READ_COMMITTED,
            ),
        )
        try {
            bindReplica()
        } catch (failure: Exception) {
            factory.close()
            throw failure
        }
    }

    fun <T> transaction(retryInsert: Boolean = false, work: (HibernateIncidentAdapter) -> T): T =
        factory.committedTransaction(retryInsert) { work(HibernateIncidentAdapter(it, config.replicaId)) }

    fun <T> syncTransaction(work: (EntityManager, HibernateIncidentAdapter) -> T): T =
        factory.committedTransaction(retryInsert = true) { work(it, HibernateIncidentAdapter(it, config.replicaId)) }

    fun createPeerSync(observer: SyncObserver = SyncObserver.NONE): PeerSync {
        val profile = HibernateIncidentAdapter.syncProfile(config.replicaId)
        return PeerSync(config.replicaId, HibernatePeerSyncStore(factory, config.schema, profile), mapOf("team" to profile), observer)
    }

    private fun bindReplica() {
        DriverManager.getConnection(config.jdbcUrl, config.jdbcUser, config.jdbcPassword).use { connection ->
            connection.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
            connection.autoCommit = false
            // Имя схемы валидируется в конфигурации.
            val table = "${config.schema}.replicanto_replica_identity"
            connection.prepareStatement(
                "insert into $table (replica_id) values (?) on conflict (singleton) do nothing",
            ).use { statement ->
                statement.setString(1, config.replicaId)
                statement.executeUpdate()
            }
            connection.createStatement().use { statement ->
                statement.executeQuery("select replica_id from $table").use { rows ->
                    check(rows.next() && rows.getString(1) == config.replicaId) {
                        "ID ${config.replicaId} не совпадает с идентификатором в хранилище."
                    }
                }
            }
            connection.commit()
        }
    }

    override fun close() {
        factory.close()
    }
}

internal fun <T> EntityManagerFactory.committedTransaction(
    retryInsert: Boolean = false,
    work: (EntityManager) -> T,
): T {
    val attempts = if (retryInsert) 3 else 1
    repeat(attempts - 1) {
        try {
            return commit(work)
        } catch (_: TeamInsertRaceException) {
            // Следующая попытка открывает новый EntityManager после отката.
        }
    }
    return commit(work)
}

private fun <T> EntityManagerFactory.commit(work: (EntityManager) -> T): T =
    createEntityManager().use { manager ->
        manager.transaction.begin()
        try {
            work(manager).also { manager.transaction.commit() }
        } finally {
            if (manager.transaction.isActive) manager.transaction.rollback()
        }
    }
