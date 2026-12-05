package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.CrdtSnapshotJson
import io.github.radonious.replicanto.GCounter
import io.github.radonious.replicanto.GSet
import io.github.radonious.replicanto.LwwRegister
import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.PnCounter
import io.github.radonious.replicanto.ReplicatedText
import jakarta.persistence.EntityManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.lang.reflect.Field
import java.lang.reflect.ParameterizedType
import java.util.UUID

/**
 * Выполняет явные команды типизированных полей и обмен полными снимками сущности.
 * Команды, экспорт и импорт выполняются внутри транзакции приложения.
 */
public class HibernateAnnotatedCrdt<T : Any>(
    manager: EntityManager,
    replicaId: String,
    private val entity: JpaReplicatedEntity<T>,
    orSets: List<JpaOrSetField<T, String>>,
) {
    private val bindings: Map<String, Binding<T, *, *, *>>
    private val adapter: HibernateCrdtAdapter

    init {
        val mapped = manager.metamodel.entity(entity.entityClass).attributes.mapNotNull { attribute ->
            val field = attribute.javaMember as? Field ?: return@mapNotNull null
            val annotation = field.getAnnotation(ReplicatedCrdt::class.java) ?: return@mapNotNull null
            require(field.getAnnotation(ReplicatedOrSet::class.java) == null) { "У поля должен быть один тип CRDT." }
            require(field.trySetAccessible()) { "JPA-поле ${attribute.name} недоступно." }
            bind(field, annotation)
        }
        val sets = orSets.map {
            require(it.entity === entity) { "Поле OR-Set относится к другой сущности." }
            Binding(it.crdt, mapOf(
                "add" to operation("element") { set: OrSet<String>, args -> set.add(args.string("element")) },
                "remove" to operation("element") { set: OrSet<String>, args -> set.remove(args.string("element")) },
            ))
        }
        val all = sets + mapped
        require(all.isNotEmpty()) { "Зарегистрируйте хотя бы одно поле CRDT." }
        val registry = JpaCrdtRegistry(manager.metamodel, *all.map { it.field }.toTypedArray())
        bindings = all.associateBy { it.field.fieldId }
        adapter = HibernateCrdtAdapter(manager, replicaId, registry)
    }

    /** Применяет команду к полю. Повтор с прежним ID и аргументами идемпотентен. */
    public fun command(id: UUID, operationId: UUID, field: String, name: String, parameters: String): CommandResult =
        requireNotNull(bindings[field]) { "Неизвестное поле CRDT $field." }
            .command(adapter, id, operationId, name, parameters)

    /** Возвращает данные создания и снимки всех зарегистрированных полей под одной блокировкой сущности. */
    public fun exportSnapshot(id: UUID): String = exportSnapshot(id, bindings.keys)

    /** Экспортирует согласованный с получателем набор [fieldIds] по стабильным ID. */
    public fun exportSnapshot(id: UUID, fieldIds: Set<String>): String {
        val selected = selectFields(fieldIds)
        val instance = adapter.lockForExport(entity, id)
        val fields = selected.mapValues { (_, binding) -> binding.export(adapter, instance, id) }
        return JsonObject(mapOf(
            "type" to JsonPrimitive(entity.entityType),
            "id" to JsonPrimitive(id.toString()),
            "creation" to parseCrdtCreation(entity.creationData.apply(instance)),
            "fields" to JsonObject(fields),
        )).toString()
    }

    /** Сливает полный снимок всех полей. Первая доставка создаёт строку в той же транзакции. */
    public fun importSnapshot(id: UUID, source: String): Unit = importSnapshot(id, source, bindings.keys)

    /**
     * Сливает ровно согласованный набор [fieldIds]. Остальные поля существующей строки сохраняются.
     * Для нового объекта обработчик создания должен вернуть нейтральные значения пропущенных CRDT.
     */
    public fun importSnapshot(id: UUID, source: String, fieldIds: Set<String>) {
        val selected = selectFields(fieldIds)
        val snapshot = jsonObject(source, "type", "id", "creation", "fields")
        require(snapshot.string("type") == entity.entityType && parseUuid(snapshot.string("id")) == id) {
            "Снимок относится к другой сущности."
        }
        val creation = parseCrdtCreation(snapshot.getValue("creation").toString()).toString()
        val fields = snapshot["fields"] as? JsonObject ?: throw IllegalArgumentException("Ожидается объект fields.")
        require(fields.keys == selected.keys) { "Снимок должен содержать согласованный набор полей." }
        val imports = selected.map { (key, binding) -> binding.prepare(id, creation, fields.getValue(key).toString()) }
        imports.forEach { it(adapter) }
    }

    private fun selectFields(fieldIds: Set<String>): Map<String, Binding<T, *, *, *>> {
        val requested = fieldIds.toSet()
        require(requested.isNotEmpty() && bindings.keys.containsAll(requested)) {
            "Профиль снимка должен содержать зарегистрированные ID CRDT-полей."
        }
        return bindings.filterKeys { it in requested }
    }

    private fun bind(member: Field, annotation: ReplicatedCrdt): Binding<T, *, *, *> {
        val id = annotation.id
        return when (annotation.kind) {
            CrdtKind.LWW_REGISTER -> {
                require(member.type == String::class.java) { "Для LWW-Register требуется String." }
                bind(member, id, "lww-register", { it as String? }, ::LwwRegister,
                    LwwRegister<String>::merge, LwwRegister<String>::snapshot, LwwRegister<String>::read,
                    CrdtSnapshotJson.lwwRegisterForStrings(), mapOf(
                        "write" to operation("value") { register: LwwRegister<String>, args -> register.write(args.string("value")) },
                    ))
            }
            CrdtKind.PN_COUNTER -> {
                requireLong(member)
                bind(member, id, "pn-counter", { it as Long }, ::PnCounter,
                    PnCounter::merge, PnCounter::snapshot, PnCounter::read, CrdtSnapshotJson.pnCounter(), mapOf(
                        "increment" to operation("amount") { counter: PnCounter, args -> counter.increment(args.amount()) },
                        "decrement" to operation("amount") { counter: PnCounter, args -> counter.decrement(args.amount()) },
                    ))
            }
            CrdtKind.G_COUNTER -> {
                requireLong(member)
                bind(member, id, "g-counter", { it as Long }, ::GCounter,
                    GCounter::merge, GCounter::snapshot, GCounter::read, CrdtSnapshotJson.gCounter(), mapOf(
                        "increment" to operation("amount") { counter: GCounter, args -> counter.increment(args.amount()) },
                    ))
            }
            CrdtKind.G_SET -> {
                val type = member.genericType as? ParameterizedType
                require(type?.rawType == Set::class.java && type.actualTypeArguments.singleOrNull() == String::class.java) {
                    "Для G-Set требуется Set<String>."
                }
                bind(member, id, "g-set", { (it as Set<*>).map { element -> element as String }.toSet() },
                    { GSet() }, GSet<String>::merge, GSet<String>::snapshot, GSet<String>::read,
                    CrdtSnapshotJson.gSetForStrings(), mapOf(
                        "add" to operation("element") { set: GSet<String>, args -> set.add(args.string("element")) },
                    ))
            }
            CrdtKind.REPLICATED_TEXT -> {
                require(member.type == String::class.java) { "Для ReplicatedText требуется String." }
                bind(member, id, "replicated-text", { it as String }, ::ReplicatedText,
                    ReplicatedText::merge, ReplicatedText::snapshot, ReplicatedText::read, CrdtSnapshotJson.text(), mapOf(
                        "insert" to operation("index", "text") { text: ReplicatedText, args ->
                            text.insert(args.integer("index"), args.string("text"))
                        },
                        "remove" to operation("from", "until") { text: ReplicatedText, args ->
                            text.remove(args.integer("from"), args.integer("until"))
                        },
                    ))
            }
        }
    }

    private fun <V, S, C> bind(
        member: Field, id: String, kind: String, read: (Any?) -> V, empty: (String) -> C,
        merge: (C, S) -> Unit, snapshot: (C) -> S, project: (C) -> V, codec: CrdtSnapshotJson<S>,
        operations: Map<String, FieldOperation<C>>,
    ): Binding<T, V, S, C> = Binding(
        JpaCrdtField(entity, id, kind, { read(member.get(it)) }, member::set,
            empty, merge, snapshot, project, codec::encode, codec::decode),
        operations,
    )
}

private class Binding<T : Any, V, S, C>(
    val field: JpaCrdtField<T, V, S, C>,
    private val operations: Map<String, FieldOperation<C>>,
) {
    fun command(adapter: HibernateCrdtAdapter, id: UUID, operationId: UUID, name: String, source: String): CommandResult {
        val operation = requireNotNull(operations[name]) { "Команда $name недоступна для ${field.kind}." }
        val args = jsonObject(source, *operation.arguments.toTypedArray())
        return adapter.change(field, id, operationId, name, args) { operation.apply(it, args) }
    }

    fun export(adapter: HibernateCrdtAdapter, instance: T, id: UUID) =
        Json.parseToJsonElement(adapter.exportState(field, instance, id))

    fun prepare(id: UUID, creation: String, source: String): (HibernateCrdtAdapter) -> Unit {
        val state = field.decode(source)
        val snapshot = JpaCrdtSnapshot(field.entity.entityType, id, field.fieldId, creation, state)
        return { adapter -> adapter.importSnapshot(field, snapshot) }
    }
}

private data class FieldOperation<C>(val arguments: List<String>, val apply: (C, JsonObject) -> Unit)

private fun <C> operation(vararg names: String, apply: (C, JsonObject) -> Unit) =
    FieldOperation(names.toList(), apply)

private fun requireLong(member: Field) {
    require(member.type == Long::class.javaPrimitiveType) { "Для счётчика требуется long." }
}

private fun JsonObject.amount(): Long = (this["amount"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
    ?: throw IllegalArgumentException("Требуется целое число amount.")

private fun JsonObject.integer(key: String): Int = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    ?: throw IllegalArgumentException("Требуется целое число $key.")

private fun jsonObject(source: String, vararg fields: String, optionalFields: Set<String> = emptySet()): JsonObject {
    val payload = Json.parseToJsonElement(source) as? JsonObject
        ?: throw IllegalArgumentException("Ожидается объект JSON.")
    require(payload.keys - optionalFields == fields.toSet()) { "Ожидаемые поля: ${fields.joinToString()}." }
    return payload
}

private fun JsonObject.string(key: String): String =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: throw IllegalArgumentException("Для поля $key нужна строка.")

private fun parseUuid(source: String): UUID = UUID.fromString(source).also {
    require(it.toString().equals(source, ignoreCase = true)) { "Некорректный UUID." }
}
