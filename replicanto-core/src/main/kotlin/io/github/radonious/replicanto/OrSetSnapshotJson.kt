package io.github.radonious.replicanto

import kotlin.jvm.JvmStatic
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * Читает и записывает полный снимок OR-Set в JSON-формате версии 1.
 * Для обмена снимками реплики используют совместимые сериализаторы элементов.
 */
public class OrSetSnapshotJson<E>(elementSerializer: KSerializer<E>) {
    private val serializer = SnapshotV1.serializer(elementSerializer)

    /** Записывает все добавления и метки удаления в один JSON-объект. */
    public fun encode(snapshot: OrSetSnapshot<E>): String {
        snapshot.indexAdditionsByTag()
        return Json.encodeToString(serializer, SnapshotV1(VERSION, snapshot.additions, snapshot.removedTags))
    }

    /**
     * Восстанавливает полный снимок из JSON с явно указанной версией.
     * Счётчики добавлений и меток удаления должны быть положительными целыми числами в диапазоне Long.
     */
    public fun decode(source: String): OrSetSnapshot<E> {
        val payload = Json.parseToJsonElement(source) as? JsonObject
            ?: throw SerializationException("An OR-Set snapshot must be a JSON object.")
        val version = (payload["version"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            ?: throw SerializationException("An OR-Set snapshot must contain an integer version.")
        if (version != VERSION) {
            throw SerializationException("Unsupported OR-Set snapshot version: $version.")
        }

        val additions = payload["additions"] as? JsonArray
            ?: throw SerializationException("An OR-Set snapshot must contain an additions array.")
        val removedTags = payload["removedTags"] as? JsonArray
            ?: throw SerializationException("An OR-Set snapshot must contain a removedTags array.")
        additions.forEach { requireTagCounter((it as? JsonObject)?.get("tag")) }
        removedTags.forEach(::requireTagCounter)

        val decoded = Json.decodeFromJsonElement(serializer, payload)
        return OrSetSnapshot(decoded.additions, decoded.removedTags).also { it.indexAdditionsByTag() }
    }

    private fun requireTagCounter(tag: JsonElement?) {
        val counter = (tag as? JsonObject)?.get("counter") as? JsonPrimitive
        if (counter == null || counter.isString || !POSITIVE_INTEGER.matches(counter.content) ||
            counter.content.toLongOrNull() == null
        ) {
            throw SerializationException("An OR-Set tag counter must be a positive JSON integer in the Long range.")
        }
    }

    public companion object {
        /** Создаёт кодек для OR-Set со строковыми элементами. */
        @JvmStatic
        public fun forStrings(): OrSetSnapshotJson<String> = OrSetSnapshotJson(String.serializer())

        private const val VERSION = 1
        private val POSITIVE_INTEGER = Regex("[1-9][0-9]*")
    }
}

@Serializable
private data class SnapshotV1<E>(
    val version: Int,
    val additions: Set<OrSetAddition<E>>,
    val removedTags: Set<OrSetTag>,
)
