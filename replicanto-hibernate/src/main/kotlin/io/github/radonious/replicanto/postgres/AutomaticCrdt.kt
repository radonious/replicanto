package io.github.radonious.replicanto.postgres

import kotlinx.serialization.json.Json
import org.hibernate.Session
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.boot.Metadata
import org.hibernate.boot.spi.BootstrapContext
import org.hibernate.engine.spi.EntityEntry
import org.hibernate.engine.spi.EntityEntryExtraState
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.engine.spi.SessionImplementor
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

/**
 * Подключает автоматическое сохранение шести типов CRDT к одному Hibernate SessionFactory.
 * Поля OR-Set используют [ReplicatedOrSet], остальные типы — [ReplicatedCrdt].
 * Правьте обычные JPA-поля управляемой сущности внутри транзакции. При flush счётчики применяют
 * разность значений, множества сохраняют добавления, регистр записывает изменённое значение,
 * текст сохраняет наблюдавшиеся вставки и удаления. Снимок и видимая проекция фиксируются вместе.
 */
public class AutomaticCrdt(private val replicaId: String) : Integrator {
    init {
        require(replicaId.isNotBlank()) { "ID реплики не должен быть пустым." }
    }

    override fun integrate(metadata: Metadata, bootstrapContext: BootstrapContext, sessionFactory: SessionFactoryImplementor) {
        AutomaticOrSet(replicaId).integrate(metadata, bootstrapContext, sessionFactory)
        val sqlContext = sessionFactory.sqlStringGenerationContext
        val dialect = sqlContext.dialect
        val mappings = metadata.entityBindings.mapNotNull { binding ->
            val entity = binding.mappedClass ?: return@mapNotNull null
            val fields = binding.propertyClosure.mapIndexedNotNull { index, property ->
                val member = property.getGetter(entity).member
                val annotation = (member as? AnnotatedElement)?.getAnnotation(ReplicatedCrdt::class.java)
                    ?: return@mapIndexedNotNull null
                val field = requireNotNull(member as? Field) { "Автоматический CRDT требует JPA-доступа через поля." }
                require(field.getAnnotation(ReplicatedOrSet::class.java) == null && !Modifier.isFinal(field.modifiers) &&
                    field.trySetAccessible() && !property.isLazy && property.isInsertable && property.isUpdatable &&
                    property.value is BasicValue && property.value.table == binding.table && property.columns.size == 1) {
                    "Ожидается изменяемое JPA-поле для ${entity.name}.${field.name}."
                }
                require(annotation.id.isNotBlank()) { "ID CRDT-поля не должен быть пустым." }
                require(field.supports(annotation.kind)) { "Неподходящий тип поля ${entity.name}.${field.name} для ${annotation.kind}." }
                AutomaticField(annotation.id, annotation.kind, field, index, property.columns.single().getQuotedName(dialect))
            }
            if (fields.isEmpty()) return@mapNotNull null
            val annotation = requireNotNull(entity.getAnnotation(ReplicatedEntity::class.java)) {
                "Для автоматического CRDT требуется @ReplicatedEntity на ${entity.name}."
            }
            require(annotation.type.isNotBlank()) { "Тип реплицируемой сущности не должен быть пустым." }
            require(binding.identifier.type.returnedClass == UUID::class.java && binding.identifier.columns.size == 1 &&
                binding.tableClosure.size == 1 && !binding.isVersioned && !binding.isCached) {
                "Автоматический CRDT требует UUID-ключ и одну таблицу без @Version и кэша второго уровня: ${entity.name}."
            }
            val orSetIds = binding.propertyClosure.mapNotNull {
                (it.getGetter(entity).member as? AnnotatedElement)?.getAnnotation(ReplicatedOrSet::class.java)?.id
            }
            val ids = fields.map(AutomaticField::id) + orSetIds
            require(ids.toSet().size == ids.size) { "Повторяется ID CRDT-поля в ${entity.name}." }
            binding.setDynamicUpdate(true)
            val schema = (binding.table.schemaIdentifier ?: sqlContext.defaultSchema)?.render(dialect)
            binding.entityName to AutomaticEntity(
                entity, annotation.type, sqlContext.format(binding.table.qualifiedTableName),
                binding.identifier.columns.single().getQuotedName(dialect),
                qualifiedTable(schema, "replicanto_crdt_state"), qualifiedTable(schema, "replicanto_replica_identity"),
                qualifiedTable(schema, "replicanto_entity"), fields,
            )
        }.toMap()
        require(mappings.values.map { it.type }.toSet().size == mappings.size) {
            "Типы сущностей с автоматическим CRDT должны различаться."
        }
        val listener = AutomaticCrdtEvents(replicaId, mappings)
        val registry = sessionFactory.eventListenerRegistry
        registry.appendListeners(EventType.POST_INSERT, listener)
        registry.prependListeners(EventType.POST_LOAD, listener)
        registry.prependListeners(EventType.FLUSH_ENTITY, listener)
        registry.appendListeners(EventType.PRE_UPDATE, listener)
        registry.prependListeners(EventType.MERGE, listener)
    }

    public companion object {
        /**
         * Создаёт начальный снимок [fieldId] существующей строки по её видимому значению.
         * Вызывайте внутри транзакции в свежей сессии, до загрузки сущности и начала независимых записей.
         * Возвращает `true` при создании снимка и `false`, если снимок уже был сохранён.
         */
        @JvmStatic
        public fun initializeExisting(session: Session, entityClass: Class<*>, id: UUID, fieldId: String): Boolean {
            check(session.isJoinedToTransaction) { "Для инициализации CRDT нужна активная транзакция." }
            val listener = session.unwrap(SessionImplementor::class.java).factory.eventListenerRegistry
                .getEventListenerGroup(EventType.POST_LOAD).listeners().filterIsInstance<AutomaticCrdtEvents>().singleOrNull()
            checkNotNull(listener) { "Для SessionFactory должен быть зарегистрирован AutomaticCrdt." }
            if (!listener.owns(entityClass, fieldId)) return AutomaticOrSet.initializeExisting(session, entityClass, id, fieldId)
            return session.doReturningWork { listener.initializeExisting(it, entityClass, id, fieldId) }
        }
    }
}

private fun Field.supports(kind: CrdtKind): Boolean = when (kind) {
    CrdtKind.G_COUNTER, CrdtKind.PN_COUNTER -> type == Long::class.javaPrimitiveType
    CrdtKind.LWW_REGISTER, CrdtKind.REPLICATED_TEXT -> type == String::class.java
    CrdtKind.G_SET -> type == Set::class.java &&
        (genericType as? ParameterizedType)?.actualTypeArguments?.singleOrNull() == String::class.java &&
        getAnnotation(JdbcTypeCode::class.java)?.value == SqlTypes.JSON
}

private fun qualifiedTable(schema: String?, table: String): String = listOfNotNull(schema, table).joinToString(".")

private data class AutomaticEntity(
    val entityClass: Class<*>, val type: String, val table: String, val key: String, val states: String,
    val identity: String, val registry: String, val fields: List<AutomaticField>,
)

private data class AutomaticField(val id: String, val kind: CrdtKind, val member: Field, val index: Int, val column: String) {
    val codec = automaticCodec(kind)
    fun read(entity: Any): Any? = codec.read(member.get(entity))
    fun write(entity: Any, value: Any?) {
        if (read(entity) != value || kind == CrdtKind.G_SET && member.get(entity) !is LinkedHashSet<*>) {
            member.set(entity, if (kind == CrdtKind.G_SET) LinkedHashSet(value as Set<*>) else value)
        }
    }
}

/** Наблюдавшиеся снимки принадлежат конкретной управляемой сущности, а не всему процессу. */
internal class AutomaticCrdtState : EntityEntryExtraState {
    val observed = linkedMapOf<String, AutomaticSnapshot>()
    val explicit = hashSetOf<String>()
    private var next: EntityEntryExtraState? = null

    override fun addExtraState(extraState: EntityEntryExtraState) {
        val following = next
        if (following == null) next = extraState else following.addExtraState(extraState)
    }

    override fun <T : EntityEntryExtraState> getExtraState(extraStateType: Class<T>): T? =
        if (extraStateType.isInstance(this)) extraStateType.cast(this) else next?.getExtraState(extraStateType)
}

internal fun EntityEntry.automaticCrdtState(): AutomaticCrdtState? = getExtraState(AutomaticCrdtState::class.java)

private fun EntityEntry.ensureAutomaticState(): AutomaticCrdtState =
    automaticCrdtState() ?: AutomaticCrdtState().also(::addExtraState)

private class AutomaticCrdtEvents(private val replicaId: String, private val mappings: Map<String, AutomaticEntity>) :
    PostInsertEventListener, PostLoadEventListener, FlushEntityEventListener, PreUpdateEventListener, MergeEventListener {
    fun owns(entityClass: Class<*>, fieldId: String): Boolean = mappings.values.any { mapping ->
        mapping.entityClass == entityClass && mapping.fields.any { it.id == fieldId }
    }

    fun initializeExisting(connection: Connection, entityClass: Class<*>, id: UUID, fieldId: String): Boolean {
        val mapping = mappings.values.single { it.entityClass == entityClass }
        val field = mapping.fields.single { it.id == fieldId }
        lock(connection, mapping, id)
        if (readSnapshot(connection, mapping, id, field) != null) return false
        val value = connection.prepareStatement(
            "select cast(${field.column} as text) from ${mapping.table} where ${mapping.key} = ?",
        ).use { statement ->
            statement.setObject(1, id)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "Реплицируемая сущность $id отсутствует." }
                field.kind.parseProjection(rows.getString(1))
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
        writeSnapshot(connection, mapping, id, field, field.codec.initial(replicaId, value))
        return true
    }

    override fun onPostInsert(event: PostInsertEvent) {
        val mapping = mappings[event.persister.entityName] ?: return
        val entry = checkNotNull(event.session.persistenceContextInternal.getEntry(event.entity))
        val state = entry.ensureAutomaticState()
        val id = event.id as UUID
        val fields = mapping.fields.filterNot { ExplicitCrdtInsert.owns(event.entity, it.id) }
        for (field in mapping.fields - fields.toSet()) {
            val imported = checkNotNull(ExplicitCrdtInsert.snapshotValue(event.entity, field.id))
            state.observed[field.id] = field.codec.fromSnapshot(replicaId, imported)
        }
        if (fields.isEmpty()) return
        event.session.jdbcCoordinator.executeBatch()
        event.session.doWork { connection ->
            checkIdentity(connection, mapping)
            for (field in fields) {
                val initial = field.codec.initial(replicaId, event.state[field.index])
                val final = applyChange(connection, mapping, id, field, initial, initial, field.read(event.entity), true)
                state.observed[field.id] = final
                field.write(event.entity, final.projection)
                entry.loadedState?.set(field.index, final.projection)
            }
        }
    }

    override fun onPostLoad(event: PostLoadEvent) {
        val mapping = mappings[event.persister.entityName] ?: return
        val entry = checkNotNull(event.session.persistenceContextInternal.getEntry(event.entity))
        val state = entry.ensureAutomaticState()
        event.session.doWork { connection ->
            for (field in mapping.fields) {
                val snapshot = readOrEmpty(connection, mapping, event.id as UUID, field, field.read(event.entity))
                state.observed[field.id] = snapshot
                field.write(event.entity, snapshot.projection)
                entry.loadedState?.set(field.index, snapshot.projection)
            }
        }
    }

    override fun onFlushEntity(event: FlushEntityEvent) {
        val entry = event.entityEntry
        val mapping = mappings[entry.persister.entityName] ?: return
        if (entry.status != Status.MANAGED || !entry.isExistsInDatabase) return
        val state = checkNotNull(entry.automaticCrdtState()) { "Для управляемых CRDT-полей отсутствует наблюдавшийся снимок." }
        val changes = mapping.fields.filter { field ->
            field.id !in state.explicit && field.read(event.entity) != state.observed.getValue(field.id).projection
        }
        if (changes.isEmpty()) return
        event.session.doWork { connection ->
            val id = entry.id as UUID
            lock(connection, mapping, id)
            checkIdentity(connection, mapping)
            for (field in changes) {
                val observed = state.observed.getValue(field.id)
                val current = readOrEmpty(connection, mapping, id, field, observed.projection)
                val final = applyChange(connection, mapping, id, field, observed, current, field.read(event.entity))
                state.observed[field.id] = final
                field.write(event.entity, final.projection)
            }
        }
    }

    override fun onPreUpdate(event: PreUpdateEvent): Boolean {
        val mapping = mappings[event.persister.entityName] ?: return false
        val state = checkNotNull(event.session.persistenceContextInternal.getEntry(event.entity)?.automaticCrdtState())
        val fields = mapping.fields.filterNot { it.id in state.explicit }
        if (fields.isEmpty()) return false
        event.session.doWork { connection ->
            val id = event.id as UUID
            lock(connection, mapping, id)
            for (field in fields) {
                val observed = state.observed.getValue(field.id)
                val current = readOrEmpty(connection, mapping, id, field, observed.projection)
                val desired = field.read(event.entity)
                val final = if (desired != observed.projection) {
                    checkIdentity(connection, mapping)
                    applyChange(connection, mapping, id, field, observed, current, desired)
                } else current
                state.observed[field.id] = final
                field.write(event.entity, final.projection)
                event.state[field.index] = final.projection
            }
        }
        return false
    }

    override fun onMerge(event: MergeEvent) {
        val original = event.original ?: return
        require(mappings.values.none { it.entityClass.isInstance(original) } || event.session.contains(original)) {
            "Для автоматического CRDT загрузите сущность в текущей транзакции и измените поля."
        }
    }

    override fun onMerge(event: MergeEvent, copiedAlready: MergeContext) = onMerge(event)

    private fun applyChange(
        connection: Connection, mapping: AutomaticEntity, id: UUID, field: AutomaticField,
        observed: AutomaticSnapshot, current: AutomaticSnapshot, desired: Any?, initialize: Boolean = false,
    ): AutomaticSnapshot {
        val final = if (observed.projection == desired) current else field.codec.update(replicaId, observed, current, desired)
        if (initialize || final.json != current.json) writeSnapshot(connection, mapping, id, field, final)
        if (current.projection != final.projection) {
            val parameter = if (field.kind == CrdtKind.G_SET) "cast(? as jsonb)" else "?"
            connection.prepareStatement("update ${mapping.table} set ${field.column} = $parameter where ${mapping.key} = ?").use {
                if (field.kind == CrdtKind.G_SET) {
                    @Suppress("UNCHECKED_CAST")
                    it.setString(1, Json.encodeToString(final.projection as Set<String>))
                } else it.setObject(1, final.projection)
                it.setObject(2, id)
                check(it.executeUpdate() == 1)
            }
        }
        return final
    }

    private fun lock(connection: Connection, mapping: AutomaticEntity, id: UUID) {
        connection.prepareStatement("select 1 from ${mapping.table} where ${mapping.key} = ? for update").use {
            it.setObject(1, id)
            it.executeQuery().use { rows -> check(rows.next()) { "Реплицируемая сущность $id отсутствует." } }
        }
    }

    private fun checkIdentity(connection: Connection, mapping: AutomaticEntity) {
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
        connection: Connection, mapping: AutomaticEntity, id: UUID, field: AutomaticField, observed: Any?,
    ): AutomaticSnapshot = readSnapshot(connection, mapping, id, field) ?: field.codec.empty(replicaId).also {
        check(it.projection == observed) { "Для непустого поля ${field.id} отсутствует снимок." }
    }

    private fun readSnapshot(connection: Connection, mapping: AutomaticEntity, id: UUID, field: AutomaticField): AutomaticSnapshot? =
        connection.prepareStatement("select snapshot from ${mapping.states} where entity_type = ? and entity_id = ? and field_id = ?").use {
            it.target(mapping, id, field)
            it.executeQuery().use { rows -> if (rows.next()) field.codec.decode(replicaId, rows.getString(1)) else null }
        }

    private fun writeSnapshot(connection: Connection, mapping: AutomaticEntity, id: UUID, field: AutomaticField, snapshot: AutomaticSnapshot) {
        connection.prepareStatement(
            "insert into ${mapping.states} (entity_type, entity_id, field_id, snapshot) values (?, ?, ?, cast(? as jsonb)) " +
                "on conflict (entity_type, entity_id, field_id) do update set snapshot = excluded.snapshot",
        ).use {
            it.target(mapping, id, field)
            it.setString(4, snapshot.json)
            it.executeUpdate()
        }
    }

    private fun PreparedStatement.target(mapping: AutomaticEntity, id: UUID, field: AutomaticField) {
        setString(1, mapping.type)
        setObject(2, id)
        setString(3, field.id)
    }

    override fun requiresPostCommitHandling(persister: EntityPersister): Boolean = false
}
