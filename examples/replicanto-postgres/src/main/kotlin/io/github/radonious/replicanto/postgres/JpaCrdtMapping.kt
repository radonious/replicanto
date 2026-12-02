package io.github.radonious.replicanto.postgres

import jakarta.persistence.metamodel.Metamodel
import java.util.UUID

/** Связывает состояние CRDT и формат снимка с отображаемым полем JPA-сущности. */
internal class JpaCrdtField<T : Any, V, S, C>(
    val entity: JpaReplicatedEntity<T>,
    val fieldId: String,
    val kind: String,
    val read: (T) -> V,
    val write: (T, V) -> Unit,
    val empty: (String) -> C,
    val merge: (C, S) -> Unit,
    val snapshot: (C) -> S,
    val project: (C) -> V,
    val encode: (S) -> String,
    val decode: (String) -> S,
) {
    init {
        require(fieldId.isNotBlank() && kind.isNotBlank())
    }
}

internal data class JpaCrdtSnapshot<S>(
    val entityType: String,
    val entityId: UUID,
    val fieldId: String,
    val creationJson: String,
    val state: S,
)

/** Проверяет идентификаторы полей и JPA-ключи независимо от типа CRDT. */
internal class JpaCrdtRegistry(metamodel: Metamodel, vararg fields: JpaCrdtField<*, *, *, *>) {
    private val registered = fields.toSet()

    init {
        require(fields.map { it.entity.entityType to it.fieldId }.toSet().size == fields.size) {
            "Повтор идентификатора CRDT-поля."
        }
        val entities = fields.map { it.entity }.distinct()
        require(entities.map { it.entityType }.toSet().size == entities.size) {
            "Тип сущности должен иметь одно описание."
        }
        require(entities.map { it.entityClass }.toSet().size == entities.size) {
            "JPA-класс должен иметь один устойчивый тип."
        }
        for (entity in entities) {
            val managed = metamodel.entity(entity.entityClass)
            require(managed.hasSingleIdAttribute() && managed.idType.javaType == UUID::class.java) {
                "Для ${entity.entityType} требуется одиночный UUID-ключ JPA."
            }
        }
    }

    internal fun requireRegistered(field: JpaCrdtField<*, *, *, *>) {
        require(field in registered) { "Поле ${field.entity.entityType}/${field.fieldId} (${field.kind}) не зарегистрировано." }
    }
}
