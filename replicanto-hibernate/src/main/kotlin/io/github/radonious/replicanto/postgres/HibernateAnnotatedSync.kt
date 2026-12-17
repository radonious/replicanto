package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.sync.SyncCodec
import io.github.radonious.replicanto.sync.SyncObjectId
import jakarta.persistence.EntityManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.UUID

/**
 * Подключает поля [HibernateAnnotatedCrdt] к обмену сущностями, включая первое создание на принимающей стороне.
 * Ключи [fieldCodecs] задают профиль полей, одинаковый у всех участников обмена.
 * Зарегистрируйте этот объект как хранилищную проекцию и как кодек типа [JpaReplicatedEntity.entityType].
 */
public class HibernateAnnotatedSync<T : Any>(
    private val replicaId: String,
    private val entity: JpaReplicatedEntity<T>,
    orSets: List<JpaOrSetField<T, String>>,
    fieldCodecs: Map<String, SyncCodec>,
) : SyncCodec, HibernateSyncProjection {
    private val orSets: List<JpaOrSetField<T, String>> = orSets.toList()
    private val codecs: Map<String, SyncCodec> = fieldCodecs.toSortedMap()

    init {
        require(codecs.isNotEmpty() && codecs.keys.none(String::isBlank)) { "Задайте ID синхронизируемых полей." }
    }

    override fun load(manager: EntityManager, objectId: SyncObjectId): ByteArray? {
        val id = entityId(objectId)
        val adapter = HibernateAnnotatedCrdt(manager, replicaId, entity, orSets)
        return try {
            mergeSnapshots(null, adapter.exportSnapshot(id, codecs.keys).encodeToByteArray())
        } catch (_: ReplicatedEntityNotFoundException) {
            null
        }
    }

    override fun save(manager: EntityManager, objectId: SyncObjectId, snapshot: ByteArray) {
        val id = entityId(objectId)
        HibernateAnnotatedCrdt(manager, replicaId, entity, orSets).importSnapshot(id, decodeUtf8(snapshot), codecs.keys)
    }

    override fun mergeSnapshots(current: ByteArray?, incoming: ByteArray): ByteArray {
        val previous = current?.let(::parse)
        val received = parse(incoming)
        require(previous == null || previous.metadata == received.metadata) {
            "Данные создания снимка не совпадают с локальными."
        }
        val fields = codecs.mapValues { (id, codec) ->
            val merged = codec.mergeSnapshots(previous?.field(id), received.field(id))
            Json.parseToJsonElement(decodeUtf8(merged))
        }
        return received.withFields(fields)
    }

    override fun deltaBetween(base: ByteArray, current: ByteArray): ByteArray? {
        val previous = parse(base)
        val present = parse(current)
        if (previous.metadata != present.metadata) return null
        val fields = codecs.mapValues { (id, codec) ->
            val delta = codec.deltaBetween(previous.field(id), present.field(id)) ?: return null
            Json.parseToJsonElement(decodeUtf8(delta))
        }
        return present.withFields(fields)
    }

    override fun mergeDelta(current: ByteArray, delta: ByteArray): ByteArray? {
        val previous = parse(current)
        val received = parse(delta)
        if (previous.metadata != received.metadata) return null
        val fields = codecs.mapValues { (id, codec) ->
            val merged = codec.mergeDelta(previous.field(id), received.field(id)) ?: return null
            Json.parseToJsonElement(decodeUtf8(merged))
        }
        return previous.withFields(fields)
    }

    private fun entityId(objectId: SyncObjectId): UUID {
        require(objectId.type == entity.entityType) { "ID относится к другому типу сущности." }
        return parseStableUuid(objectId.id)
    }

    private fun parse(payload: ByteArray): AnnotatedPayload {
        val source = Json.parseToJsonElement(decodeUtf8(payload)) as? JsonObject
        require(source != null && source.keys == setOf("type", "id", "creation", "fields")) {
            "Некорректный снимок сущности."
        }
        require(source["type"] == JsonPrimitive(entity.entityType)) { "Снимок относится к другому типу." }
        val id = source["id"] as? JsonPrimitive
        require(id != null && id.isString) { "Снимок должен содержать UUID." }
        parseStableUuid(id.content)
        val fields = source["fields"] as? JsonObject
        require(fields != null && fields.keys == codecs.keys) { "Снимок должен содержать согласованный набор полей." }
        val creation = parseCrdtCreation(source.getValue("creation").toString())
        return AnnotatedPayload(
            mapOf("type" to source.getValue("type"), "id" to id, "creation" to canonicalCreation(creation)),
            fields,
        )
    }
}

private data class AnnotatedPayload(val metadata: Map<String, JsonElement>, val fields: JsonObject) {
    fun field(id: String): ByteArray = fields.getValue(id).toString().encodeToByteArray()

    fun withFields(fields: Map<String, JsonElement>): ByteArray =
        JsonObject(metadata + ("fields" to JsonObject(fields))).toString().encodeToByteArray()
}

private fun decodeUtf8(bytes: ByteArray): String = try {
    Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
} catch (failure: CharacterCodingException) {
    throw IllegalArgumentException("Ожидается JSON в UTF-8.", failure)
}

private fun parseStableUuid(source: String): UUID = UUID.fromString(source).also {
    require(it.toString() == source) { "Ожидается каноническая запись UUID." }
}

private fun canonicalCreation(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.toSortedMap().mapValues { (_, nested) -> canonicalCreation(nested) })
    is JsonArray -> JsonArray(value.map(::canonicalCreation))
    is JsonPrimitive -> if (value.isString) value else {
        value.content.toBigDecimalOrNull()?.let { JsonPrimitive(it.stripTrailingZeros()) } ?: value
    }
}
