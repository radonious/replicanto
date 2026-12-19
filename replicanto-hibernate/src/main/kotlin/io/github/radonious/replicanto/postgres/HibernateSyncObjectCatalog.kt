package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.sync.SyncObjectCatalog
import io.github.radonious.replicanto.sync.SyncObjectId
import jakarta.persistence.EntityManagerFactory
import org.hibernate.Session

/**
 * Обнаруживает объекты из таблиц Replicanto, включая новые локальные и импортированные сущности.
 * [entityTypes] — типы сущностей с проекцией Hibernate, [snapshotTypes] — типы снимков без проекции.
 * Указывайте только типы, кодеки которых зарегистрированы в PeerSync, и ту же [schema], что у хранилища.
 * Каталог читает только зафиксированные строки отдельным соединением; миграции не требуется менять.
 */
public class HibernateSyncObjectCatalog @JvmOverloads constructor(
    private val factory: EntityManagerFactory,
    private val replicaId: String,
    entityTypes: Set<String> = emptySet(),
    snapshotTypes: Set<String> = emptySet(),
    private val schema: String = "public",
) : SyncObjectCatalog {
    private val entityTypes = entityTypes.toSet()
    private val snapshotTypes = snapshotTypes.toSet()

    init {
        require(schema.matches(Regex("[a-z_][a-z0-9_]{0,62}"))) { "Некорректное имя схемы PostgreSQL." }
        SyncObjectId(replicaId, "catalog")
        require(this.entityTypes.isNotEmpty() || this.snapshotTypes.isNotEmpty()) { "Укажите типы объектов каталога." }
        require(this.entityTypes.intersect(this.snapshotTypes).isEmpty()) { "Тип объекта должен иметь один источник снимка." }
        (this.entityTypes + this.snapshotTypes).forEach { SyncObjectId(it, "catalog") }
    }

    override fun objects(): Collection<SyncObjectId> = factory.createEntityManager().use { manager ->
        manager.unwrap(Session::class.java).doReturningWork { connection ->
            buildSet {
                if (entityTypes.isNotEmpty()) {
                    val placeholders = entityTypes.joinToString(",") { "?" }
                    connection.prepareStatement(
                        "SELECT entity_type, entity_id FROM \"$schema\".replicanto_entity WHERE entity_type IN ($placeholders)",
                    ).use { statement ->
                        entityTypes.forEachIndexed { index, type -> statement.setString(index + 1, type) }
                        statement.executeQuery().use { rows ->
                            while (rows.next()) add(SyncObjectId(rows.getString(1), rows.getString(2)))
                        }
                    }
                }
                if (snapshotTypes.isNotEmpty()) {
                    val placeholders = snapshotTypes.joinToString(",") { "?" }
                    connection.prepareStatement(
                        "SELECT object_type, object_id FROM \"$schema\".replicanto_sync_object " +
                            "WHERE replica_id = ? AND snapshot IS NOT NULL AND object_type IN ($placeholders)",
                    ).use { statement ->
                        statement.setString(1, replicaId)
                        snapshotTypes.forEachIndexed { index, type -> statement.setString(index + 2, type) }
                        statement.executeQuery().use { rows ->
                            while (rows.next()) add(SyncObjectId(rows.getString(1), rows.getString(2)))
                        }
                    }
                }
            }
        }
    }
}
