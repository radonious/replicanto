package io.github.radonious.replicanto.postgres

/** Устойчивый тип реплицируемой JPA-сущности и имена для повтора первой вставки. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
public annotation class ReplicatedEntity(public val type: String, public val table: String, public val primaryKeyConstraint: String)

/** Устойчивый идентификатор поля OR-Set. */
@Target(AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER)
@Retention(AnnotationRetention.RUNTIME)
public annotation class ReplicatedOrSet(public val id: String)

/** Тип CRDT, с которым связывается поле сущности. */
public enum class CrdtKind { LWW_REGISTER, PN_COUNTER, G_COUNTER, G_SET, REPLICATED_TEXT }

/** Стабильный идентификатор и тип поля CRDT в JPA-маппинге с доступом через поля. */
@Target(AnnotationTarget.FIELD)
@Retention(AnnotationRetention.RUNTIME)
public annotation class ReplicatedCrdt(public val id: String, public val kind: CrdtKind)
