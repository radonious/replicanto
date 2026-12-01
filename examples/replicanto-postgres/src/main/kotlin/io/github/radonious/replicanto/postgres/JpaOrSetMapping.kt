package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.OrSetSnapshot
import io.github.radonious.replicanto.OrSetSnapshotJson
import jakarta.persistence.metamodel.Metamodel
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.ParameterizedType
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import java.util.UUID
import java.util.function.BiConsumer
import java.util.function.BiFunction
import java.util.function.Function

/** Устойчивый тип реплицируемой JPA-сущности и имена для повтора первой вставки. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
public annotation class ReplicatedEntity(public val type: String, public val table: String, public val primaryKeyConstraint: String)

/** Устойчивый идентификатор поля OR-Set. */
@Target(AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER)
@Retention(AnnotationRetention.RUNTIME)
public annotation class ReplicatedOrSet(public val id: String)

/** Описывает создание JPA-сущности и её устойчивые идентификаторы. Метаданные создания — объект JSON. */
public class JpaReplicatedEntity<T : Any>(
    public val entityType: String,
    public val entityClass: Class<T>,
    public val id: Function<T, UUID>,
    public val creationData: Function<T, String>,
    public val construct: BiFunction<UUID, String, T>,
    internal val table: String,
    internal val primaryKeyConstraint: String,
) {
    init {
        require(entityType.isNotBlank() && table.isNotBlank() && primaryKeyConstraint.isNotBlank())
    }

    public companion object {
        /** Создаёт описание из аннотации и одиночного UUID-ключа JPA. */
        @JvmStatic
        public fun <T : Any> fromAnnotations(
            metamodel: Metamodel,
            entityClass: Class<T>,
            creationData: Function<T, String>,
            construct: BiFunction<UUID, String, T>,
        ): JpaReplicatedEntity<T> {
            val annotation = requireNotNull(entityClass.getAnnotation(ReplicatedEntity::class.java)) {
                "Сущность должна иметь @ReplicatedEntity."
            }
            val managed = metamodel.entity(entityClass)
            require(managed.hasSingleIdAttribute() && managed.idType.javaType == UUID::class.java) {
                "Для ${annotation.type} требуется одиночный UUID-ключ JPA."
            }
            val member = managed.getId(UUID::class.java).javaMember
            val readId: Function<T, UUID> = when (member) {
                is Field -> {
                    check(member.trySetAccessible()) { "JPA-ключ недоступен." }
                    Function { member.get(it) as UUID }
                }
                is Method -> {
                    check(member.trySetAccessible()) { "JPA-ключ недоступен." }
                    Function { member.invoke(it) as UUID }
                }
                else -> error("Неизвестный вид JPA-ключа.")
            }
            return JpaReplicatedEntity(annotation.type, entityClass, readId, creationData, construct,
                annotation.table, annotation.primaryKeyConstraint)
        }
    }
}

/** Связывает OR-Set с видимым полем приложения. Операции добавления и удаления проходят через адаптер. */
public class JpaOrSetField<T : Any, E>(
    public val entity: JpaReplicatedEntity<T>,
    public val fieldId: String,
    public val elementSerializer: KSerializer<E>,
    internal val read: Function<T, Set<E>>,
    internal val write: BiConsumer<T, Set<E>>,
) {
    internal val codec = OrSetSnapshotJson(elementSerializer)

    init {
        require(fieldId.isNotBlank())
    }

    public companion object {
        /** Проверяет JPA-атрибут Set<String> и берёт ID поля из @ReplicatedOrSet. */
        @JvmStatic
        public fun <T : Any> fromAnnotatedStrings(
            metamodel: Metamodel,
            entity: JpaReplicatedEntity<T>,
            attributeName: String,
            read: Function<T, Set<String>>,
            write: BiConsumer<T, Set<String>>,
        ): JpaOrSetField<T, String> {
            val member = metamodel.entity(entity.entityClass).getAttribute(attributeName).javaMember
            val annotated = when (member) {
                is Field -> member.getAnnotation(ReplicatedOrSet::class.java) to member.genericType
                is Method -> member.getAnnotation(ReplicatedOrSet::class.java) to member.genericReturnType
                else -> error("Неизвестный вид атрибута JPA.")
            }
            val annotation = requireNotNull(annotated.first) { "Для $attributeName нужна аннотация @ReplicatedOrSet." }
            val type = annotated.second as? ParameterizedType
            require(type?.rawType == Set::class.java && type.actualTypeArguments.singleOrNull() == String::class.java) {
                "Для $attributeName требуется Set<String>."
            }
            return forStrings(entity, annotation.id, read, write)
        }

        /** Удобная точка входа для строкового поля в Java-приложениях. */
        @JvmStatic
        public fun <T : Any> forStrings(
            entity: JpaReplicatedEntity<T>,
            fieldId: String,
            read: Function<T, Set<String>>,
            write: BiConsumer<T, Set<String>>,
        ): JpaOrSetField<T, String> = JpaOrSetField(entity, fieldId, String.serializer(), read, write)
    }
}

/** Проверяет стабильные имена и UUID-идентификаторы зарегистрированных сущностей. */
public class JpaOrSetRegistry(metamodel: Metamodel, vararg fields: JpaOrSetField<*, *>) {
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

    internal fun requireRegistered(field: JpaOrSetField<*, *>) {
        require(field in registered) { "Поле ${field.entity.entityType}/${field.fieldId} не зарегистрировано." }
    }
}

public data class JpaOrSetSnapshot<E>(
    public val entityType: String,
    public val entityId: UUID,
    public val fieldId: String,
    public val creationJson: String,
    public val state: OrSetSnapshot<E>,
)
