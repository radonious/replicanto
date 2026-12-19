package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetSnapshot
import io.github.radonious.replicanto.OrSetSnapshotJson
import kotlinx.serialization.json.Json
import org.hibernate.Session
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.boot.Metadata
import org.hibernate.boot.spi.BootstrapContext
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.engine.spi.SessionImplementor
import org.hibernate.engine.spi.Status
import org.hibernate.event.spi.EventType
import org.hibernate.event.spi.FlushEntityEvent
import org.hibernate.event.spi.FlushEntityEventListener
import org.hibernate.event.spi.MergeContext
import org.hibernate.event.spi.MergeEvent
import org.hibernate.event.spi.MergeEventListener
import org.hibernate.event.spi.PersistContext
import org.hibernate.event.spi.PersistEvent
import org.hibernate.event.spi.PersistEventListener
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
        val sqlContext = sessionFactory.sqlStringGenerationContext
        val dialect = sqlContext.dialect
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
                ReplicatedSetField(set.id, field, index, property.columns.single().getQuotedName(dialect))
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
            // Обычный Hibernate UPDATE иначе отправляет и неизменённые поля устаревшей сущности.
            binding.setDynamicUpdate(true)
            val schema = (binding.table.schemaIdentifier ?: sqlContext.defaultSchema)?.render(dialect)
            binding.entityName to ReplicatedSetEntity(
                entity, annotation.type, sqlContext.format(binding.table.qualifiedTableName),
                binding.identifier.columns.single().getQuotedName(dialect),
                qualified(schema, "replicanto_crdt_state"), qualified(schema, "replicanto_replica_identity"),
                qualified(schema, "replicanto_entity"), fields,
            )
        }.toMap()
        require(mappings.values.map { it.type }.toSet().size == mappings.size) {
            "Типы сущностей с автоматическим OR-Set должны различаться."
        }
        val listener = OrSetEvents(replicaId, mappings)
        val registry = sessionFactory.eventListenerRegistry
        registry.appendListeners(EventType.PERSIST, listener)
        registry.appendListeners(EventType.PERSIST_ONFLUSH, listener)
        registry.appendListeners(EventType.PRE_INSERT, listener)
        registry.appendListeners(EventType.POST_INSERT, listener)
        registry.appendListeners(EventType.POST_LOAD, listener)
        registry.prependListeners(EventType.FLUSH_ENTITY, listener)
        registry.appendListeners(EventType.PRE_UPDATE, listener)
        registry.prependListeners(EventType.MERGE, listener)
    }

    public companion object {
        /**
         * Создаёт начальный снимок [fieldId] существующей строки [entityClass] по её видимому набору.
         * Вызывайте внутри транзакции в свежей сессии, до загрузки сущности и начала независимых записей.
         * Возвращает `true` при создании снимка и `false`, если снимок уже был сохранён.
         */
        @JvmStatic
        public fun initializeExisting(session: Session, entityClass: Class<*>, id: UUID, fieldId: String): Boolean {
            check(session.isJoinedToTransaction) { "Для инициализации OR-Set нужна активная транзакция." }
            val listener = session.unwrap(SessionImplementor::class.java).factory.eventListenerRegistry
                .getEventListenerGroup(EventType.POST_LOAD).listeners().filterIsInstance<OrSetEvents>().singleOrNull()
            checkNotNull(listener) { "Для SessionFactory должен быть зарегистрирован AutomaticOrSet." }
            return session.doReturningWork { listener.initializeExisting(it, entityClass, id, fieldId) }
        }
    }
}

private fun qualified(schema: String?, table: String): String = listOfNotNull(schema, table).joinToString(".")

private data class ReplicatedSetEntity(
    val entityClass: Class<*>, val type: String, val table: String, val key: String, val states: String,
    val identity: String, val registry: String, val fields: List<ReplicatedSetField>,
)

private data class ReplicatedSetField(val id: String, val member: Field, val index: Int, val column: String) {
    fun read(entity: Any): Set<String> {
        val source = member.get(entity) as? Set<*> ?: error("Поле ${member.name} должно содержать Set.")
        return source.map { it as? String ?: error("Поле ${member.name} должно содержать строки.") }.toSet()
    }

    fun trackedOrNull(entity: Any): TrackedSet? = (member.get(entity) as? TrackedSet)
        ?.takeIf { it.belongsTo(entity, member) }

    fun tracked(entity: Any): TrackedSet = trackedOrNull(entity)
        ?: error("Заменять аннотированное поле ${member.name} целиком нельзя. Используйте методы Set.")

    fun insertValues(entity: Any, previous: Any?): Set<String> {
        val tracker = trackedOrNull(entity)
        check(previous !is TrackedSet || previous === tracker) {
            "Заменять аннотированное поле ${member.name} целиком нельзя. Используйте методы Set."
        }
        check(member.get(entity) !is TrackedSet || tracker != null) {
            "Поле ${member.name} содержит Set другого владельца."
        }
        return read(entity)
    }

    fun attach(entity: Any, snapshot: OrSetSnapshot<String>) {
        val existing = trackedOrNull(entity)
        if (existing == null) member.set(entity, TrackedSet(entity, member, snapshot))
        else existing.reset(snapshot)
    }
}

private class OrSetEvents(
    private val replicaId: String, private val mappings: Map<String, ReplicatedSetEntity>,
) : PersistEventListener, PreInsertEventListener, PostInsertEventListener, PostLoadEventListener, FlushEntityEventListener,
    PreUpdateEventListener, MergeEventListener {
    private val json = OrSetSnapshotJson.forStrings()

    fun initializeExisting(connection: Connection, entityClass: Class<*>, id: UUID, fieldId: String): Boolean {
        val mapping = requireNotNull(mappings.values.singleOrNull { it.entityClass == entityClass }) {
            "Класс ${entityClass.name} не зарегистрирован для автоматического OR-Set."
        }
        val field = requireNotNull(mapping.fields.singleOrNull { it.id == fieldId }) {
            "Поле $fieldId не зарегистрировано для автоматического OR-Set в ${entityClass.name}."
        }
        lock(connection, mapping, id)
        if (readSnapshot(connection, mapping, id, field) != null) return false
        val values = connection.prepareStatement(
            "select cast(${field.column} as text) from ${mapping.table} where ${mapping.key} = ?",
        ).use { statement ->
            statement.setObject(1, id)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "Реплицируемая сущность $id отсутствует." }
                Json.decodeFromString<Set<String>>(checkNotNull(rows.getString(1)) { "Поле $fieldId содержит SQL NULL." })
            }
        }
        checkIdentity(connection, mapping)
        connection.prepareStatement(
            "insert into ${mapping.registry} (entity_type, entity_id) values (?, ?) on conflict do nothing",
        ).use { statement ->
            statement.setString(1, mapping.type)
            statement.setObject(2, id)
            statement.executeUpdate()
        }
        writeSnapshot(connection, mapping, id, field, initialSnapshot(values))
        return true
    }

    override fun onPersist(event: PersistEvent) {
        val entity = event.`object`
        val entry = event.session.persistenceContextInternal.getEntry(entity) ?: return
        if (entry.isExistsInDatabase) return
        val mapping = mappings[entry.persister.entityName] ?: return
        val state = entry.loadedState ?: return
        for (field in mapping.fields) {
            if (ExplicitCrdtInsert.owns(entity, field.id)) continue
            val values = field.insertValues(entity, state[field.index])
            if (field.trackedOrNull(entity) == null) field.attach(entity, initialSnapshot(values))
            state[field.index] = field.tracked(entity)
        }
    }

    override fun onPersist(event: PersistEvent, createdAlready: PersistContext) = onPersist(event)

    private fun initialSnapshot(values: Set<String>): OrSetSnapshot<String> =
        OrSet<String>(replicaId).apply { values.sorted().forEach(::add) }.snapshot()

    override fun onPreInsert(event: PreInsertEvent): Boolean {
        val mapping = mappings[event.persister.entityName] ?: return false
        for (field in mapping.fields.filterNot { ExplicitCrdtInsert.owns(event.entity, it.id) }) {
            val values = field.insertValues(event.entity, event.state[field.index])
            field.attach(event.entity, initialSnapshot(values))
            event.state[field.index] = values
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
        val loadedState = event.session.persistenceContextInternal.getEntry(event.entity)?.loadedState
        event.session.doWork { connection ->
            checkIdentity(connection, mapping)
            for (field in automaticFields) {
                @Suppress("UNCHECKED_CAST")
                val inserted = event.state[field.index] as Set<String>
                val tracker = field.tracked(event.entity)
                val projection = applyChanges(connection, mapping, entityId, field, tracker, initialSnapshot(inserted))
                // Проекция уже сохранена. Следующий flush не должен считать её новой правкой.
                loadedState?.set(field.index, projection)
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
                // Даже если AUTO_FLUSH не запустит ORM UPDATE, проекция сохраняется вместе со снимком.
                applyChanges(connection, mapping, id, field, set, current)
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
                val tracker = field.tracked(event.entity)
                val snapshot = readOrEmpty(connection, mapping, id, field, event.entity, allowPending = tracker.hasChanges)
                if (tracker.hasChanges) {
                    checkIdentity(connection, mapping)
                    event.state[field.index] = applyChanges(connection, mapping, id, field, tracker, snapshot)
                } else {
                    tracker.reset(snapshot)
                    event.state[field.index] = field.read(event.entity)
                }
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

    private fun applyChanges(
        connection: Connection, mapping: ReplicatedSetEntity, id: UUID, field: ReplicatedSetField,
        tracker: TrackedSet, current: OrSetSnapshot<String>,
    ): Set<String> {
        val crdt = OrSet<String>(replicaId).apply { merge(current) }
        tracker.applyTo(crdt)
        val snapshot = crdt.snapshot()
        val projection = crdt.read()
        writeSnapshot(connection, mapping, id, field, snapshot)
        if (visible(current) != projection) {
            connection.prepareStatement("update ${mapping.table} set ${field.column} = cast(? as jsonb) where ${mapping.key} = ?").use {
                it.setString(1, encodeProjection(projection))
                it.setObject(2, id)
                check(it.executeUpdate() == 1)
            }
        }
        tracker.reset(snapshot)
        return projection
    }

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
        readSnapshot(connection, mapping, id, field)?.let { return it }
        check(if (allowPending) field.tracked(entity).startedEmpty else field.read(entity).isEmpty()) {
            "Для непустого поля ${field.id} отсутствует снимок."
        }
        return OrSetSnapshot(emptySet(), emptySet())
    }

    private fun readSnapshot(
        connection: Connection, mapping: ReplicatedSetEntity, id: UUID, field: ReplicatedSetField,
    ): OrSetSnapshot<String>? = connection.prepareStatement(
        "select snapshot from ${mapping.states} where entity_type = ? and entity_id = ? and field_id = ?",
    ).use { statement ->
        statement.target(mapping, id, field)
        statement.executeQuery().use { rows ->
            if (rows.next()) json.decode(rows.getString(1)) else null
        }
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

    fun snapshotValue(entity: Any, fieldId: String): Any? =
        if (owns(entity, fieldId)) current.get().snapshot else null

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
