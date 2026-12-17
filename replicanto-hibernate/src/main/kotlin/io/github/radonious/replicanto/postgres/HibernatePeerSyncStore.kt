package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.sync.SyncObjectId
import io.github.radonious.replicanto.sync.SyncObjectTransaction
import io.github.radonious.replicanto.sync.SyncStore
import io.github.radonious.replicanto.sync.SyncVersion
import jakarta.persistence.EntityManager
import jakarta.persistence.EntityManagerFactory
import org.hibernate.Session
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet

/** Связывает полные снимки с данными приложения в транзакции хранилища обмена. */
public interface HibernateSyncProjection {
    /** Читает согласованный снимок под блокировкой записи. Возвращает null для отсутствующей сущности. */
    public fun load(manager: EntityManager, objectId: SyncObjectId): ByteArray?

    /** Сохраняет снимок и пользовательскую проекцию в той же транзакции [manager]. */
    public fun save(manager: EntityManager, objectId: SyncObjectId, snapshot: ByteArray)
}

/**
 * Хранит состояние обмена в PostgreSQL. [factory] использует ресурсно-локальные транзакции READ COMMITTED.
 * При наличии [projection] локальные снимки перечитываются из таблиц приложения перед обменом и записью.
 * Примените миграции из ресурсов `db/replicanto` в той же [schema].
 */
public class HibernatePeerSyncStore(
    private val factory: EntityManagerFactory,
    private val schema: String = "public",
    private val projection: HibernateSyncProjection? = null,
) : SyncStore {
    init {
        require(schema.matches(Regex("[a-z_][a-z0-9_]{0,62}"))) { "Некорректное имя схемы PostgreSQL." }
    }

    override fun <T> transaction(
        replicaId: String,
        objectId: SyncObjectId,
        action: (SyncObjectTransaction) -> T,
    ): T = factory.createEntityManager().use { manager ->
        val transaction = manager.transaction
        transaction.begin()
        try {
            val result = manager.unwrap(Session::class.java).doReturningWork { connection ->
                val locked = LockedSyncObject(connection, schema, replicaId, objectId, manager, projection)
                action(locked)
            }
            transaction.commit()
            result
        } catch (failure: Throwable) {
            if (transaction.isActive) {
                try {
                    transaction.rollback()
                } catch (rollbackFailure: RuntimeException) {
                    failure.addSuppressed(rollbackFailure)
                }
            }
            throw failure
        }
    }
}

private class LockedSyncObject(
    private val connection: Connection,
    schema: String,
    private val replicaId: String,
    private val objectId: SyncObjectId,
    private val manager: EntityManager,
    private val projection: HibernateSyncProjection?,
) : SyncObjectTransaction {
    private val objects = "\"$schema\".replicanto_sync_object"
    private val peers = "\"$schema\".replicanto_sync_peer"
    private val key = "replica_id = ? AND object_type = ? AND object_id = ?"
    private var revision: Long
    private var snapshot: ByteArray?
    private var loadedProjection = false

    init {
        withKey("INSERT INTO $objects (replica_id, object_type, object_id) VALUES (?, ?, ?) ON CONFLICT DO NOTHING") {
            it.executeUpdate()
        }
        val (storedRevision, storedSnapshot) = withKey("SELECT revision, snapshot FROM $objects WHERE $key FOR UPDATE") {
            it.executeQuery().use { row ->
                check(row.next())
                row.getLong(1) to row.getBytes(2)
            }
        }
        revision = storedRevision
        snapshot = storedSnapshot
    }

    override fun current(): SyncVersion? {
        if (!loadedProjection && projection != null) {
            val actual = projection.load(manager, objectId)
            if (!actual.contentEquals(snapshot)) {
                if (actual == null) {
                    storeSnapshot(null, revision)
                    withKey("UPDATE $peers SET received_revision = NULL WHERE $key") { it.executeUpdate() }
                } else {
                    storeSnapshot(actual, Math.incrementExact(revision))
                }
            }
            loadedProjection = true
        }
        return snapshot?.let { SyncVersion(revision, it.copyOf()) }
    }

    override fun writeCurrent(snapshot: ByteArray) {
        current()
        projection?.save(manager, objectId, snapshot.copyOf())
        storeSnapshot(snapshot, Math.incrementExact(revision))
    }

    override fun acknowledged(peerId: String): SyncVersion? =
        readPeer("ack_revision, ack_snapshot", peerId) { row ->
            val snapshot = row.getBytes(2) ?: return@readPeer null
            SyncVersion(row.getLong(1), snapshot)
        }

    override fun acknowledge(peerId: String, version: SyncVersion) {
        withKey(
            """
            INSERT INTO $peers (replica_id, object_type, object_id, peer_id, ack_revision, ack_snapshot)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (replica_id, object_type, object_id, peer_id)
            DO UPDATE SET ack_revision = excluded.ack_revision, ack_snapshot = excluded.ack_snapshot
            """.trimIndent(),
        ) {
            it.setString(4, peerId)
            it.setLong(5, version.revision)
            it.setBytes(6, version.snapshot)
            it.executeUpdate()
        }
    }

    override fun received(peerId: String): Long? =
        readPeer("received_revision", peerId) { row -> row.getLong(1).takeUnless { row.wasNull() } }

    override fun recordReceipt(peerId: String, revision: Long) {
        withKey(
            """
            INSERT INTO $peers (replica_id, object_type, object_id, peer_id, received_revision)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (replica_id, object_type, object_id, peer_id)
            DO UPDATE SET received_revision = excluded.received_revision
            """.trimIndent(),
        ) {
            it.setString(4, peerId)
            it.setLong(5, revision)
            it.executeUpdate()
        }
    }

    private fun storeSnapshot(value: ByteArray?, revision: Long) {
        withKey("UPDATE $objects SET snapshot = ?, revision = ? WHERE $key", first = 3) {
            it.setBytes(1, value)
            it.setLong(2, revision)
            it.executeUpdate()
        }
        this.revision = revision
        snapshot = value?.copyOf()
    }

    private fun <T> readPeer(columns: String, peerId: String, read: (ResultSet) -> T?): T? =
        withKey("SELECT $columns FROM $peers WHERE $key AND peer_id = ?") {
            it.setString(4, peerId)
            it.executeQuery().use { row -> if (row.next()) read(row) else null }
        }

    private inline fun <T> withKey(sql: String, first: Int = 1, action: (PreparedStatement) -> T): T =
        connection.prepareStatement(sql).use { statement ->
            statement.setString(first, replicaId)
            statement.setString(first + 1, objectId.type)
            statement.setString(first + 2, objectId.id)
            action(statement)
        }
}
