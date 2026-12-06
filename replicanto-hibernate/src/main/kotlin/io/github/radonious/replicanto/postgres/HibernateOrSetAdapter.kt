package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetDelta
import io.github.radonious.replicanto.OrSetSnapshot
import io.github.radonious.replicanto.OrSetSnapshotJson
import io.github.radonious.replicanto.OrSetTag
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

public enum class CommandResult {
    APPLIED,
    ALREADY_APPLIED,
}

public class OperationMismatchException(operationId: UUID) :
    IllegalArgumentException("Параметры команды с ID $operationId не совпадают с сохранёнными.")

public class ReplicatedEntityNotFoundException(entityType: String, id: UUID) :
    IllegalArgumentException("Сущность $entityType/$id не найдена.")

public class ReplicatedEntityConflictException(entityType: String, id: UUID) :
    IllegalArgumentException("Данные создания сущности $entityType/$id конфликтуют с сохранёнными.")

/** После конфликта первичного ключа вызов повторяется в новой транзакции и с новым EntityManager. */
public class ReplicatedEntityInsertRaceException internal constructor(cause: Throwable) :
    PersistenceException("Другая транзакция уже создала сущность.", cause)

/** Адаптер OR-Set для транзакций приложения с изоляцией PostgreSQL READ COMMITTED. */
public class HibernateOrSetAdapter(
    entityManager: EntityManager,
    replicaId: String,
    registry: JpaOrSetRegistry,
) {
    private val adapter = HibernateCrdtAdapter(entityManager, replicaId, registry.crdt)

    public fun <T : Any, E> create(
        field: JpaOrSetField<T, E>,
        entityId: UUID,
        operationId: UUID,
        creationJson: String,
        initialElement: E,
    ): CommandResult {
        val creation = parseCrdtCreation(creationJson)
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

    /** Применяет добавления и удаления как одну идемпотентную команду. Наборы должны быть непересекающимися. */
    public fun <T : Any, E> edit(
        field: JpaOrSetField<T, E>,
        entityId: UUID,
        operationId: UUID,
        additions: Set<E>,
        removals: Set<E>,
    ): CommandResult {
        val added = additions.associateWith { canonicalElement(Json.encodeToJsonElement(field.elementSerializer, it)) }
        val removed = removals.associateWith { canonicalElement(Json.encodeToJsonElement(field.elementSerializer, it)) }
        require(added.keys.none(removed::containsKey)) { "Добавления и удаления не должны пересекаться." }
        val orderedAdditions = added.entries.sortedBy { it.value.toString() }
        val orderedRemovals = removed.entries.sortedBy { it.value.toString() }
        val params = buildJsonObject {
            put("additions", JsonArray(orderedAdditions.map { it.value }))
            put("removals", JsonArray(orderedRemovals.map { it.value }))
        }
        return change(field, entityId, operationId, "edit", params) { set ->
            orderedRemovals.forEach { set.remove(it.key) }
            orderedAdditions.forEach { set.add(it.key) }
        }
    }

    public fun <T : Any, E> read(field: JpaOrSetField<T, E>, entityId: UUID): Set<E>? =
        adapter.read(field.crdt, entityId)

    /**
     * Сохраняет весь список [labels] относительно доверенного снимка [observed], выданного при открытии формы.
     * Удаляет только теги, которые были активны в этом снимке. Повтор с тем же [operationId] идемпотентен.
     */
    public fun <T : Any> setLabels(
        field: JpaOrSetField<T, String>,
        entityId: UUID,
        operationId: UUID,
        observed: JpaOrSetSnapshot<String>,
        labels: Set<String>,
    ): CommandResult {
        require(observed.entityType == field.entity.entityType && observed.entityId == entityId &&
            observed.fieldId == field.fieldId) { "Исходный снимок относится к другой сущности или полю." }

        val byTag = compareBy<OrSetTag>({ it.replicaId }, { it.counter })
        val baseline = OrSetSnapshot(
            observed.state.additions.sortedWith(compareBy(byTag) { it.tag }).toSet(),
            observed.state.removedTags.sortedWith(byTag).toSet(),
        )
        val target = labels.toSortedSet()
        val active = baseline.additions.filter { it.tag !in baseline.removedTags }
        val visible = active.map { it.element }.toSet()
        val removals = active.filter { it.element !in target }.map { it.tag }.toSet()
        val additions = target.filter { it !in visible }
        val encoded = OrSetSnapshotJson.forStrings().encode(baseline)
        val digest = MessageDigest.getInstance("SHA-256").digest(encoded.encodeToByteArray())
        val params = buildJsonObject {
            put("observed", HexFormat.of().formatHex(digest))
            put("labels", kotlinx.serialization.json.JsonArray(
                target.map { Json.encodeToJsonElement(field.elementSerializer, it) },
            ))
        }
        return change(field, entityId, operationId, "set-labels", params) { set ->
            // Проверяем, что снимок формы входит в историю этой строки под блокировкой.
            set.deltaSince(baseline)
            check(set.mergeDelta(OrSetDelta(emptySet(), removals)))
            additions.forEach(set::add)
        }
    }

    /** Читает снимок и данные создания из БД в свежем контексте чтения. */
    public fun <T : Any, E> exportSnapshot(field: JpaOrSetField<T, E>, entityId: UUID): JpaOrSetSnapshot<E>? =
        adapter.exportSnapshot(field.crdt, entityId)?.let {
            JpaOrSetSnapshot(it.entityType, it.entityId, it.fieldId, it.creationJson, it.state)
        }

    public fun <T : Any, E> importSnapshot(field: JpaOrSetField<T, E>, snapshot: JpaOrSetSnapshot<E>): Unit =
        adapter.importSnapshot(
            field.crdt,
            JpaCrdtSnapshot(snapshot.entityType, snapshot.entityId, snapshot.fieldId, snapshot.creationJson, snapshot.state),
        )

    /** Создаёт сущность с прикладными параметрами для проверки повтора операции. */
    public fun <T : Any, E> create(
        field: JpaOrSetField<T, E>,
        entityId: UUID,
        operationId: UUID,
        creation: JsonObject,
        initialElement: E,
        params: JsonObject,
    ): CommandResult = adapter.create(field.crdt, entityId, operationId, creation, { it.add(initialElement) }, params)

    /** Применяет именованную прикладную команду и сохраняет её параметры для проверки повтора. */
    public fun <T : Any, E> change(
        field: JpaOrSetField<T, E>,
        entityId: UUID,
        operationId: UUID,
        commandName: String,
        params: JsonObject,
        mutate: (OrSet<E>) -> Unit,
    ): CommandResult = adapter.change(field.crdt, entityId, operationId, commandName, params, mutate)

    private fun <E> elementParameters(field: JpaOrSetField<*, E>, value: E): JsonObject = buildJsonObject {
        put("element", Json.encodeToJsonElement(field.elementSerializer, value))
    }
}


// JSONB не сохраняет порядок ключей объекта и нормализует числовые представления.
private fun canonicalElement(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.toSortedMap().mapValues { (_, value) -> canonicalElement(value) })
    is JsonArray -> JsonArray(element.map(::canonicalElement))
    is JsonPrimitive -> if (element.isString) element else {
        element.content.toBigDecimalOrNull()?.let { JsonPrimitive(it.stripTrailingZeros()) } ?: element
    }
}
