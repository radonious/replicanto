package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.OrSet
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
import kotlinx.serialization.json.buildJsonObject
import org.hibernate.Session
import org.postgresql.util.PSQLException
import java.util.UUID

public class ReplicatedEntityNotFoundException(entityType: String, id: UUID) :
    IllegalArgumentException("Сущность $entityType/$id не найдена.")

public class ReplicatedEntityConflictException(entityType: String, id: UUID) :
    IllegalArgumentException("Данные создания сущности $entityType/$id конфликтуют с сохранёнными.")

/** После конфликта первичного ключа вызов повторяется в новой транзакции и с новым EntityManager. */
public class ReplicatedEntityInsertRaceException internal constructor(cause: Throwable) :
    PersistenceException("Другая транзакция уже создала сущность.", cause)

/** Адаптер OR-Set для транзакций приложения с изоляцией PostgreSQL READ COMMITTED. */
public class HibernateOrSetAdapter(
    private val entityManager: EntityManager,
    private val replicaId: String,
    private val registry: JpaOrSetRegistry,
) {
    init {
        require(replicaId.isNotBlank()) { "ID реплики не должен быть пустым." }
        requirePostgresText(replicaId)
    }

    public fun <T : Any, E> create(
        field: JpaOrSetField<T, E>,
        entityId: UUID,
        operationId: UUID,
        creationJson: String,
        initialElement: E,
    ): CommandResult {
        val creation = creationObject(creationJson)
        val params = buildJsonObject {
            put("creation", creation)
            put("element", Json.encodeToJsonElement(field.elementSerializer, initialElement))
        }
        return create(field, entityId, operationId, creation, initialElement, params)
    }

    public fun <T : Any, E> add(
        field: JpaOrSetField<T, E>, entityId: UUID, operationId: UUID, element: E,
    ): CommandResult = change(field, entityId, operationId, "add", elementParameters(field, element)) {
        it.add(element)
    }

    public fun <T : Any, E> remove(
        field: JpaOrSetField<T, E>, entityId: UUID, operationId: UUID, element: E,
    ): CommandResult = change(field, entityId, operationId, "remove", elementParameters(field, element)) {
        it.remove(element)
    }

    public fun <T : Any, E> read(field: JpaOrSetField<T, E>, entityId: UUID): Set<E>? {
        registry.requireRegistered(field)
        return entityManager.find(field.entity.entityClass, entityId)?.let { field.read.apply(it).toSet() }
    }

    /** Читает снимок и данные создания из БД в свежем контексте чтения. */
    public fun <T : Any, E> exportSnapshot(field: JpaOrSetField<T, E>, entityId: UUID): JpaOrSetSnapshot<E>? {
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
        val creation = creationObject(field.entity.creationData.apply(row.get(0, field.entity.entityClass)))
        return JpaOrSetSnapshot(
            field.entity.entityType, entityId, field.fieldId, creation.toString(),
            field.codec.decode(row.get(1, String::class.java)),
        )
    }

    public fun <T : Any, E> importSnapshot(field: JpaOrSetField<T, E>, snapshot: JpaOrSetSnapshot<E>): Unit {
        registry.requireRegistered(field)
        requireTransaction()
        require(snapshot.entityType == field.entity.entityType && snapshot.fieldId == field.fieldId) {
            "Снимок относится к другому типу или полю."
        }
        val creation = creationObject(snapshot.creationJson)
        requirePostgresJson(Json.parseToJsonElement(field.codec.encode(snapshot.state)))

        val entity = lockEntity(field.entity, snapshot.entityId)
        if (entity == null) {
            val incoming = OrSet<E>(replicaId).also { it.merge(snapshot.state) }
            insert(field, snapshot.entityId, creation, incoming)
            return
        }
        if (!sameJson(creationObject(field.entity.creationData.apply(entity)), creation)) {
            throw ReplicatedEntityConflictException(field.entity.entityType, snapshot.entityId)
        }
        update(field, entity) { it.merge(snapshot.state) }
    }

    internal fun <T : Any, E> create(
        field: JpaOrSetField<T, E>,
        entityId: UUID,
        operationId: UUID,
        creation: JsonObject,
        initialElement: E,
        params: JsonObject,
    ): CommandResult = command(field, entityId, operationId, "create", params) {
        if (lockEntity(field.entity, entityId) != null) {
            throw ReplicatedEntityConflictException(field.entity.entityType, entityId)
        }
        insert(field, entityId, creation, OrSet<E>(replicaId).also { it.add(initialElement) })
    }

    internal fun <T : Any, E> change(
        field: JpaOrSetField<T, E>,
        entityId: UUID,
        operationId: UUID,
        commandName: String,
        params: JsonObject,
        mutate: (OrSet<E>) -> Unit,
    ): CommandResult = command(field, entityId, operationId, commandName, params) {
        val entity = lockEntity(field.entity, entityId)
            ?: throw ReplicatedEntityNotFoundException(field.entity.entityType, entityId)
        update(field, entity, mutate)
    }

    private fun command(
        field: JpaOrSetField<*, *>,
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

    private fun <T : Any> lockEntity(mapping: JpaReplicatedEntity<T>, id: UUID): T? {
        val entity = entityManager.find(mapping.entityClass, id, LockModeType.PESSIMISTIC_WRITE) ?: return null
        // Flush сохраняет правки этого контекста перед перечитыванием уже загруженных объектов.
        entityManager.flush()
        entityManager.refresh(entity)
        return entity
    }

    private fun <T : Any, E> update(field: JpaOrSetField<T, E>, entity: T, mutate: (OrSet<E>) -> Unit) {
        val id = CrdtFieldId(field.entity.entityType, field.entity.id.apply(entity), field.fieldId)
        val state = entityManager.find(CrdtState::class.java, id)
        val set = OrSet<E>(replicaId)
        if (state == null) {
            check(field.read.apply(entity).isEmpty()) { "Для непустого поля $id отсутствует снимок." }
        } else {
            entityManager.refresh(state)
            set.merge(field.codec.decode(state.snapshot))
        }
        mutate(set)
        val snapshot = field.codec.encode(set.snapshot())
        field.write.accept(entity, set.read())
        if (state == null) entityManager.persist(CrdtState(id, snapshot)) else state.snapshot = snapshot
    }

    private fun <T : Any, E> insert(
        field: JpaOrSetField<T, E>,
        entityId: UUID,
        creation: JsonObject,
        set: OrSet<E>,
    ) {
        val mapping = field.entity
        val entity = mapping.construct.apply(entityId, creation.toString())
        require(mapping.id.apply(entity) == entityId) { "Созданная сущность имеет неверный UUID." }
        require(sameJson(creationObject(mapping.creationData.apply(entity)), creation)) {
            "Созданная сущность не сохранила данные создания."
        }
        val snapshot = field.codec.encode(set.snapshot())
        field.write.accept(entity, set.read())
        // Первый flush отделяет прежние изменения контекста от вставки новой сущности.
        entityManager.flush()
        entityManager.persist(entity)
        try {
            entityManager.flush()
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

    private fun <E> elementParameters(field: JpaOrSetField<*, E>, value: E): JsonObject = buildJsonObject {
        put("element", Json.encodeToJsonElement(field.elementSerializer, value))
    }
}

private fun creationObject(source: String): JsonObject {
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
