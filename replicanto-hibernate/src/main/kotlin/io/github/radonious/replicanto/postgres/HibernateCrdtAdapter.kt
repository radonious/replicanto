package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.OrSetSnapshot
import jakarta.persistence.EntityManager
import jakarta.persistence.FlushModeType
import jakarta.persistence.LockModeType
import jakarta.persistence.PersistenceException
import jakarta.persistence.TransactionRequiredException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.hibernate.Session
import org.postgresql.util.PSQLException
import java.util.UUID

/** Адаптер CRDT для транзакций приложения с изоляцией PostgreSQL READ COMMITTED. */
internal class HibernateCrdtAdapter(
    private val entityManager: EntityManager,
    private val replicaId: String,
    private val registry: JpaCrdtRegistry,
) {
    init {
        require(replicaId.isNotBlank()) { "ID реплики не должен быть пустым." }
        requirePostgresText(replicaId)
    }

    public fun <T : Any, V, S, C> read(field: JpaCrdtField<T, V, S, C>, entityId: UUID): V? {
        registry.requireRegistered(field)
        return entityManager.find(field.entity.entityClass, entityId)?.let { field.read(it) }
    }

    /** Читает снимок и данные создания из БД в свежем контексте чтения. */
    public fun <T : Any, V, S, C> exportSnapshot(field: JpaCrdtField<T, V, S, C>, entityId: UUID): JpaCrdtSnapshot<S>? {
        registry.requireRegistered(field)
        val criteria = entityManager.criteriaBuilder
        val query = criteria.createTupleQuery()
        val entity = query.from(field.entity.entityClass)
        val state = query.from(CrdtState::class.java)
        val key = state.get<CrdtFieldId>("id")
        val idAttribute = entityManager.metamodel.entity(field.entity.entityClass).getId(UUID::class.java).name
        query.select(criteria.tuple(entity, state.get<String>("snapshot"))).where(
            criteria.equal(entity.get<UUID>(idAttribute), entityId),
            criteria.equal(key.get<UUID>("entityId"), entityId),
            criteria.equal(key.get<String>("entityType"), field.entity.entityType),
            criteria.equal(key.get<String>("fieldId"), field.fieldId),
        )
        val row = entityManager.createQuery(query).setFlushMode(FlushModeType.COMMIT).resultList.singleOrNull()
            ?: return null
        val creation = parseCrdtCreation(field.entity.creationData.apply(row.get(0, field.entity.entityClass)))
        return JpaCrdtSnapshot(
            field.entity.entityType, entityId, field.fieldId, creation.toString(),
            field.decode(row.get(1, String::class.java)),
        )
    }

    public fun <T : Any, V, S, C> importSnapshot(field: JpaCrdtField<T, V, S, C>, snapshot: JpaCrdtSnapshot<S>): Unit {
        registry.requireRegistered(field)
        requireTransaction()
        require(snapshot.entityType == field.entity.entityType && snapshot.fieldId == field.fieldId) {
            "Снимок относится к другому типу или полю."
        }
        val creation = parseCrdtCreation(snapshot.creationJson)
        requirePostgresJson(Json.parseToJsonElement(field.encode(snapshot.state)))

        val entity = lockEntity(field.entity, snapshot.entityId)
        if (entity == null) {
            val incoming = field.empty(replicaId).also { field.merge(it, snapshot.state) }
            insert(field, snapshot.entityId, creation, incoming)
            return
        }
        if (!sameJson(parseCrdtCreation(field.entity.creationData.apply(entity)), creation)) {
            throw ReplicatedEntityConflictException(field.entity.entityType, snapshot.entityId)
        }
        update(field, entity) { field.merge(it, snapshot.state) }
    }

    internal fun <T : Any, V, S, C> create(
        field: JpaCrdtField<T, V, S, C>,
        entityId: UUID,
        operationId: UUID,
        creation: JsonObject,
        initialize: (C) -> Unit,
        params: JsonObject,
    ): CommandResult = command(field, entityId, operationId, "create", params) {
        if (lockEntity(field.entity, entityId) != null) {
            throw ReplicatedEntityConflictException(field.entity.entityType, entityId)
        }
        insert(field, entityId, creation, field.empty(replicaId).also(initialize))
    }

    internal fun <T : Any, V, S, C> change(
        field: JpaCrdtField<T, V, S, C>,
        entityId: UUID,
        operationId: UUID,
        commandName: String,
        params: JsonObject,
        mutate: (C) -> Unit,
    ): CommandResult = command(field, entityId, operationId, commandName, params) {
        val entity = lockEntity(field.entity, entityId)
            ?: throw ReplicatedEntityNotFoundException(field.entity.entityType, entityId)
        update(field, entity, mutate)
    }

    private fun command(
        field: JpaCrdtField<*, *, *, *>,
        entityId: UUID,
        operationId: UUID,
        name: String,
        params: JsonObject,
        apply: () -> Unit,
    ): CommandResult {
        registry.requireRegistered(field)
        requireTransaction()
        requirePostgresJson(params)
        lockOperation(operationId)
        val previous = entityManager.find(AppliedOperation::class.java, operationId)
        if (previous != null) {
            if (previous.entityType != field.entity.entityType || previous.entityId != entityId ||
                previous.fieldId != field.fieldId || previous.commandName != name ||
                !sameJson(Json.parseToJsonElement(previous.commandParams), params)
            ) {
                throw OperationMismatchException(operationId)
            }
            return CommandResult.ALREADY_APPLIED
        }
        apply()
        entityManager.persist(AppliedOperation(operationId, field.entity.entityType, entityId, field.fieldId, name, params.toString()))
        return CommandResult.APPLIED
    }

    /** Блокирует сущность и возвращает данные создания для согласованного снимка всех полей. */
    fun <T : Any> lockForExport(mapping: JpaReplicatedEntity<T>, id: UUID): T {
        requireTransaction()
        return lockEntity(mapping, id) ?: throw ReplicatedEntityNotFoundException(mapping.entityType, id)
    }

    fun <T : Any, V, S, C> exportState(field: JpaCrdtField<T, V, S, C>, entity: T, id: UUID): String {
        registry.requireRegistered(field)
        val state = entityManager.find(CrdtState::class.java, CrdtFieldId(field.entity.entityType, id, field.fieldId))
        if (state != null) {
            entityManager.refresh(state)
            return state.snapshot
        }
        val empty = field.empty(replicaId)
        check(field.read(entity) == field.project(empty)) { "Для непустого поля ${field.fieldId} отсутствует снимок." }
        return field.encode(field.snapshot(empty))
    }

    private fun <T : Any> lockEntity(mapping: JpaReplicatedEntity<T>, id: UUID): T? {
        val entity = entityManager.find(mapping.entityClass, id, LockModeType.PESSIMISTIC_WRITE) ?: return null
        // Flush сохраняет правки этого контекста перед перечитыванием уже загруженных объектов.
        entityManager.flush()
        entityManager.refresh(entity)
        return entity
    }

    private fun <T : Any, V, S, C> update(field: JpaCrdtField<T, V, S, C>, entity: T, mutate: (C) -> Unit) {
        val id = CrdtFieldId(field.entity.entityType, field.entity.id.apply(entity), field.fieldId)
        val state = entityManager.find(CrdtState::class.java, id)
        val crdt = field.empty(replicaId)
        if (state == null) {
            check(field.read(entity) == field.project(crdt)) { "Для непустого поля $id отсутствует снимок." }
        } else {
            entityManager.refresh(state)
            field.merge(crdt, field.decode(state.snapshot))
        }
        mutate(crdt)
        val fullState = field.snapshot(crdt)
        val snapshot = field.encode(fullState)
        val automaticField = automaticField(entity, field.fieldId)
        field.write(entity, field.project(crdt))
        if (state == null) entityManager.persist(CrdtState(id, snapshot)) else state.snapshot = snapshot
        val automaticState = entityManager.unwrap(org.hibernate.engine.spi.SessionImplementor::class.java)
            .persistenceContextInternal.getEntry(entity)?.automaticCrdtState()
            ?.takeIf { field.fieldId in it.observed }
        if (automaticState != null) {
            automaticState.observed[field.fieldId] = AutomaticSnapshot(snapshot, field.project(crdt))
            automaticState.explicit.add(field.fieldId)
            try {
                entityManager.flush()
            } finally {
                automaticState.explicit.remove(field.fieldId)
            }
        }
        if (automaticField != null) {
            val (member, tracker) = automaticField
            @Suppress("UNCHECKED_CAST")
            tracker.reset(fullState as OrSetSnapshot<String>)
            member.set(entity, tracker)
            tracker.explicitWrite = true
            try {
                entityManager.flush()
            } finally {
                tracker.explicitWrite = false
            }
        }
    }

    private fun <T : Any, V, S, C> insert(
        field: JpaCrdtField<T, V, S, C>,
        entityId: UUID,
        creation: JsonObject,
        crdt: C,
    ) {
        val mapping = field.entity
        val entity = mapping.construct.apply(entityId, creation.toString())
        require(mapping.id.apply(entity) == entityId) { "Созданная сущность имеет неверный UUID." }
        require(sameJson(parseCrdtCreation(mapping.creationData.apply(entity)), creation)) {
            "Созданная сущность не сохранила данные создания."
        }
        val snapshot = field.encode(field.snapshot(crdt))
        field.write(entity, field.project(crdt))
        // Первый flush отделяет прежние изменения контекста от вставки новой сущности.
        entityManager.flush()
        try {
            ExplicitCrdtInsert.during(entity, field.fieldId, field.snapshot(crdt)) {
                entityManager.persist(entity)
                entityManager.flush()
            }
        } catch (failure: PersistenceException) {
            val conflict = generateSequence<Throwable>(failure) { it.cause }
                .filterIsInstance<PSQLException>()
                .any { sql ->
                    sql.sqlState == "23505" && sql.serverErrorMessage?.let { error ->
                        error.table == mapping.table && error.constraint == mapping.primaryKeyConstraint
                    } == true
                }
            if (conflict) throw ReplicatedEntityInsertRaceException(failure)
            throw failure
        }
        entityManager.persist(CrdtState(CrdtFieldId(mapping.entityType, entityId, field.fieldId), snapshot))
    }

    private fun sameJson(left: JsonElement, right: JsonElement): Boolean {
        if (left == right) return true
        // PostgreSQL JSONB нормализует числовые представления, например 1e3 и 1000.
        return entityManager.unwrap(Session::class.java).doReturningWork { connection ->
            connection.prepareStatement("select cast(? as jsonb) = cast(? as jsonb)").use { statement ->
                statement.setString(1, left.toString())
                statement.setString(2, right.toString())
                statement.executeQuery().use { result ->
                    check(result.next())
                    result.getBoolean(1)
                }
            }
        }
    }

    private fun requireTransaction() {
        if (!entityManager.isJoinedToTransaction) {
            throw TransactionRequiredException("Для записи нужна активная транзакция.")
        }
    }

    private fun lockOperation(operationId: UUID) {
        val lockKey = operationId.mostSignificantBits xor operationId.leastSignificantBits
        entityManager.unwrap(Session::class.java).doWork { connection ->
            connection.prepareStatement("select pg_advisory_xact_lock(?)").use { statement ->
                statement.setLong(1, lockKey)
                statement.execute()
            }
        }
    }
}

private fun automaticField(entity: Any, id: String): Pair<java.lang.reflect.Field, TrackedSet>? =
    generateSequence(entity.javaClass as Class<*>) { it.superclass }
        .flatMap { it.declaredFields.asSequence() }
        .filter { it.getAnnotation(ReplicatedOrSet::class.java)?.id == id && it.trySetAccessible() }
        .firstNotNullOfOrNull { field -> (field.get(entity) as? TrackedSet)?.let { field to it } }

internal fun parseCrdtCreation(source: String): JsonObject {
    val json = Json.parseToJsonElement(source) as? JsonObject
        ?: throw IllegalArgumentException("Данные создания должны быть объектом JSON.")
    requirePostgresJson(json)
    return json
}

private fun requirePostgresJson(value: JsonElement) {
    when (value) {
        is JsonObject -> value.forEach { (key, element) ->
            requirePostgresText(key)
            requirePostgresJson(element)
        }
        is JsonArray -> value.forEach(::requirePostgresJson)
        is JsonPrimitive -> if (value.isString) requirePostgresText(value.content)
    }
}

private fun requirePostgresText(value: String) {
    require('\u0000' !in value && Charsets.UTF_8.newEncoder().canEncode(value)) {
        "Строковое поле содержит символы вне формата PostgreSQL UTF-8."
    }
}
