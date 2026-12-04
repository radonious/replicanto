package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetSnapshot
import io.github.radonious.replicanto.OrSetSnapshotJson
import kotlinx.serialization.json.Json
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.boot.Metadata
import org.hibernate.boot.spi.BootstrapContext
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.engine.spi.Status
import org.hibernate.event.spi.EventType
import org.hibernate.event.spi.FlushEntityEvent
import org.hibernate.event.spi.FlushEntityEventListener
import org.hibernate.event.spi.MergeContext
import org.hibernate.event.spi.MergeEvent
import org.hibernate.event.spi.MergeEventListener
import org.hibernate.event.spi.PostInsertEvent
import org.hibernate.event.spi.PostInsertEventListener
import org.hibernate.event.spi.PostLoadEvent
import org.hibernate.event.spi.PostLoadEventListener
import org.hibernate.event.spi.PreInsertEvent
import org.hibernate.event.spi.PreInsertEventListener
import org.hibernate.event.spi.PreUpdateEvent
import org.hibernate.event.spi.PreUpdateEventListener
import org.hibernate.integrator.spi.Integrator
import org.hibernate.mapping.BasicValue
import org.hibernate.persister.entity.EntityPersister
import org.hibernate.type.SqlTypes
import java.lang.reflect.AnnotatedElement
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.sql.Connection
import java.sql.PreparedStatement
import java.util.UUID

/** Явно подключает автоматический OR-Set к одному Hibernate SessionFactory. */
public class AutomaticOrSet(private val replicaId: String) : Integrator {
    init {
        require(replicaId.isNotBlank()) { "ID реплики не должен быть пустым." }
    }

    override fun integrate(metadata: Metadata, bootstrapContext: BootstrapContext, sessionFactory: SessionFactoryImplementor) {
        val defaultSchema = sessionFactory.properties["hibernate.default_schema"]?.toString()
        val mappings = metadata.entityBindings.mapNotNull { binding ->
            val entity = binding.mappedClass ?: return@mapNotNull null
            val fields = binding.propertyClosure.mapIndexedNotNull { index, property ->
                val member = property.getGetter(entity).member
                val set = (member as? AnnotatedElement)?.getAnnotation(ReplicatedOrSet::class.java)
                    ?: return@mapIndexedNotNull null
                val field = requireNotNull(member as? Field) { "Автоматический OR-Set требует JPA-доступа через поля." }
                val type = field.genericType as? ParameterizedType
                require(field.type == Set::class.java && type?.actualTypeArguments?.singleOrNull() == String::class.java &&
                    !Modifier.isFinal(field.modifiers) && field.trySetAccessible() && !property.isLazy &&
                    property.isInsertable && property.isUpdatable && property.value is BasicValue &&
                    property.value.table == binding.table && field.getAnnotation(JdbcTypeCode::class.java)?.value == SqlTypes.JSON) {
                    "Ожидается изменяемое JSONB-поле Set<String> для ${entity.name}.${field.name}."
                }
                require(set.id.isNotBlank()) { "ID CRDT-поля не должен быть пустым." }
                ReplicatedSetField(set.id, field, index, quote(property.columns.single().name))
            }
            if (fields.isEmpty()) return@mapNotNull null
            val annotation = requireNotNull(entity.getAnnotation(ReplicatedEntity::class.java)) {
                "Для автоматического OR-Set требуется @ReplicatedEntity на ${entity.name}."
            }
            require(annotation.type.isNotBlank()) { "Тип реплицируемой сущности не должен быть пустым." }
            require(binding.identifier.type.returnedClass == UUID::class.java &&
                binding.identifier.columns.size == 1 && binding.tableClosure.size == 1 && !binding.isVersioned &&
                !binding.isCached) {
                "Автоматический OR-Set требует UUID-ключ и одну таблицу без @Version и кэша второго уровня: ${entity.name}."
            }
            require(fields.map { it.id }.toSet().size == fields.size) { "Повторяется ID CRDT-поля в ${entity.name}." }
            val schema = binding.table.schema ?: defaultSchema
            binding.entityName to ReplicatedSetEntity(
                entity, annotation.type, qualified(schema, binding.table.name), quote(binding.identifier.columns.single().name),
                qualified(schema, "replicanto_crdt_state"), qualified(schema, "replicanto_replica_identity"), fields,
            )
        }.toMap()
        require(mappings.values.map { it.type }.toSet().size == mappings.size) {
            "Типы сущностей с автоматическим OR-Set должны различаться."
        }
        val listener = OrSetEvents(replicaId, mappings)
        val registry = sessionFactory.eventListenerRegistry
        registry.appendListeners(EventType.PRE_INSERT, listener)
        registry.appendListeners(EventType.POST_INSERT, listener)
        registry.appendListeners(EventType.POST_LOAD, listener)
        registry.prependListeners(EventType.FLUSH_ENTITY, listener)
        registry.appendListeners(EventType.PRE_UPDATE, listener)
        registry.prependListeners(EventType.MERGE, listener)
    }
}

private fun quote(identifier: String): String = "\"${identifier.replace("\"", "\"\"")}\""
private fun qualified(schema: String?, table: String): String = listOfNotNull(schema, table).joinToString(".", transform = ::quote)

private data class ReplicatedSetEntity(
    val entityClass: Class<*>, val type: String, val table: String, val key: String, val states: String,
    val identity: String, val fields: List<ReplicatedSetField>,
)

private data class ReplicatedSetField(val id: String, val member: Field, val index: Int, val column: String) {
    fun read(entity: Any): Set<String> {
        val source = member.get(entity) as? Set<*> ?: error("Поле ${member.name} должно содержать Set.")
        return source.map { it as? String ?: error("Поле ${member.name} должно содержать строки.") }.toSet()
    }

    fun tracked(entity: Any): TrackedSet = member.get(entity) as? TrackedSet
        ?: error("Заменять аннотированное поле ${member.name} целиком нельзя. Используйте методы Set.")

    fun attach(entity: Any, snapshot: OrSetSnapshot<String>) {
        member.set(entity, TrackedSet(snapshot))
    }
}

private class OrSetEvents(
    private val replicaId: String, private val mappings: Map<String, ReplicatedSetEntity>,
) : PreInsertEventListener, PostInsertEventListener, PostLoadEventListener, FlushEntityEventListener,
    PreUpdateEventListener, MergeEventListener {
    private val json = OrSetSnapshotJson.forStrings()

    override fun onPreInsert(event: PreInsertEvent): Boolean {
        val mapping = mappings[event.persister.entityName] ?: return false
        mapping.fields.filterNot { ExplicitCrdtInsert.owns(event.entity, it.id) }.forEach {
            event.state[it.index] = it.read(event.entity)
        }
        return false
    }

    override fun onPostInsert(event: PostInsertEvent) {
        val mapping = mappings[event.persister.entityName] ?: return
        val entityId = event.id as UUID
        val automaticFields = mapping.fields.filterNot { ExplicitCrdtInsert.owns(event.entity, it.id) }
        for (field in mapping.fields - automaticFields.toSet()) {
            ExplicitCrdtInsert.snapshot(event.entity, field.id)?.let { field.attach(event.entity, it) }
        }
        if (automaticFields.isEmpty()) return
        event.session.jdbcCoordinator.executeBatch()
        event.session.doWork { connection ->
            checkIdentity(connection, mapping)
            for (field in automaticFields) {
                val crdt = OrSet<String>(replicaId)
                field.read(event.entity).sorted().forEach(crdt::add)
                val snapshot = crdt.snapshot()
                writeSnapshot(connection, mapping, entityId, field, snapshot)
                field.attach(event.entity, snapshot)
            }
        }
    }

    override fun onPostLoad(event: PostLoadEvent) {
        val mapping = mappings[event.persister.entityName] ?: return
        event.session.doWork { connection ->
            mapping.fields.forEach { field ->
                field.attach(event.entity, readOrEmpty(connection, mapping, event.id as UUID, field, event.entity))
            }
        }
    }

    override fun onFlushEntity(event: FlushEntityEvent) {
        val entry = event.entityEntry
        val mapping = mappings[entry.persister.entityName] ?: return
        if (entry.status != Status.MANAGED || !entry.isExistsInDatabase) return
        val changes = mapping.fields.filter { it.tracked(event.entity).hasChanges }
        if (changes.isEmpty()) return
        event.session.doWork { connection ->
            val id = entry.id as UUID
            lock(connection, mapping, id)
            checkIdentity(connection, mapping)
            for (field in changes) {
                val set = field.tracked(event.entity)
                val current = readOrEmpty(connection, mapping, id, field, event.entity, allowPending = true)
                val crdt = OrSet<String>(replicaId).apply { merge(current) }
                set.applyTo(crdt)
                val snapshot = crdt.snapshot()
                writeSnapshot(connection, mapping, id, field, snapshot)
                // AUTO_FLUSH может отказаться от ORM-обновления для запроса к другой таблице.
                // Проекция и снимок записываются вместе и в этом случае.
                if (visible(current) != crdt.read()) {
                    val projection = encodeProjection(crdt.read())
                    connection.prepareStatement("update ${mapping.table} set ${field.column} = cast(? as jsonb) where ${mapping.key} = ?").use {
                        it.setString(1, projection)
                        it.setObject(2, id)
                        check(it.executeUpdate() == 1)
                    }
                }
                set.reset(snapshot)
            }
        }
    }

    override fun onPreUpdate(event: PreUpdateEvent): Boolean {
        val mapping = mappings[event.persister.entityName] ?: return false
        val fields = mapping.fields.filterNot { it.tracked(event.entity).explicitWrite }
        if (fields.isEmpty()) return false
        event.session.doWork { connection ->
            val id = event.id as UUID
            lock(connection, mapping, id)
            for (field in fields) {
                val snapshot = readOrEmpty(connection, mapping, id, field, event.entity)
                field.tracked(event.entity).reset(snapshot)
                event.state[field.index] = field.read(event.entity)
            }
        }
        return false
    }

    override fun onMerge(event: MergeEvent) {
        val original = event.original ?: return
        require(mappings.values.none { it.entityClass.isInstance(original) } || event.session.contains(original)) {
            "Для автоматического OR-Set загрузите сущность в текущей транзакции и измените Set."
        }
    }

    override fun onMerge(event: MergeEvent, copiedAlready: MergeContext) = onMerge(event)

    private fun lock(connection: Connection, mapping: ReplicatedSetEntity, id: UUID) {
        connection.prepareStatement("select 1 from ${mapping.table} where ${mapping.key} = ? for update").use {
            it.setObject(1, id)
            it.executeQuery().use { rows -> check(rows.next()) { "Реплицируемая сущность $id отсутствует." } }
        }
    }

    private fun checkIdentity(connection: Connection, mapping: ReplicatedSetEntity) {
        connection.prepareStatement(
            "insert into ${mapping.identity} (replica_id) values (?) on conflict do nothing",
        ).use { it.setString(1, replicaId); it.executeUpdate() }
        connection.prepareStatement("select replica_id from ${mapping.identity} where singleton").use {
            it.executeQuery().use { rows ->
                check(rows.next() && rows.getString(1) == replicaId) { "ID реплики не совпадает с сохранённым в PostgreSQL." }
            }
        }
    }

    private fun readOrEmpty(
        connection: Connection, mapping: ReplicatedSetEntity, id: UUID, field: ReplicatedSetField, entity: Any,
        allowPending: Boolean = false,
    ): OrSetSnapshot<String> {
        connection.prepareStatement(
            "select snapshot from ${mapping.states} where entity_type = ? and entity_id = ? and field_id = ?",
        ).use { statement ->
            statement.target(mapping, id, field)
            statement.executeQuery().use { rows ->
                if (rows.next()) return json.decode(rows.getString(1))
            }
        }
        check(if (allowPending) field.tracked(entity).startedEmpty else field.read(entity).isEmpty()) {
            "Для непустого поля ${field.id} отсутствует снимок."
        }
        return OrSetSnapshot(emptySet(), emptySet())
    }

    private fun writeSnapshot(
        connection: Connection, mapping: ReplicatedSetEntity, id: UUID, field: ReplicatedSetField,
        snapshot: OrSetSnapshot<String>,
    ) {
        connection.prepareStatement(
            "insert into ${mapping.states} (entity_type, entity_id, field_id, snapshot) values (?, ?, ?, cast(? as jsonb)) " +
                "on conflict (entity_type, entity_id, field_id) do update set snapshot = excluded.snapshot",
        ).use { statement ->
            statement.target(mapping, id, field)
            statement.setString(4, json.encode(snapshot))
            statement.executeUpdate()
        }
    }

    private fun PreparedStatement.target(mapping: ReplicatedSetEntity, id: UUID, field: ReplicatedSetField) {
        setString(1, mapping.type)
        setObject(2, id)
        setString(3, field.id)
    }

    private fun visible(snapshot: OrSetSnapshot<String>): Set<String> =
        snapshot.additions.filter { it.tag !in snapshot.removedTags }.map { it.element }.toSet()

    private fun encodeProjection(values: Set<String>): String = Json.encodeToString(values)

    override fun requiresPostCommitHandling(persister: EntityPersister): Boolean = false
}

internal object ExplicitCrdtInsert {
    private data class Target(val entity: Any, val fieldId: String, val snapshot: Any?)
    private val current = ThreadLocal<Target>()

    fun owns(entity: Any, fieldId: String): Boolean =
        current.get()?.let { it.entity === entity && it.fieldId == fieldId } == true

    @Suppress("UNCHECKED_CAST")
    fun snapshot(entity: Any, fieldId: String): OrSetSnapshot<String>? =
        if (owns(entity, fieldId)) current.get().snapshot as? OrSetSnapshot<String> else null

    fun <T> during(entity: Any, fieldId: String, snapshot: Any?, work: () -> T): T {
        val previous = current.get()
        current.set(Target(entity, fieldId, snapshot))
        return try {
            work()
        } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }
}
