package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.OrSetSnapshot
import io.github.radonious.replicanto.OrSetSnapshotJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** Данные создания команды и полное состояние поля OR-Set. */
public data class TeamSnapshot(
    public val teamId: UUID,
    public val name: String,
    public val activeIncidents: OrSetSnapshot<String>,
)

/** Представление команды для чтения. */
public data class TeamView(
    public val teamId: UUID,
    public val name: String,
    public val activeIncidents: Set<String>,
)

internal object TeamSnapshotJson {
    private val snapshots = OrSetSnapshotJson.forStrings()

    fun encode(snapshot: TeamSnapshot): String = buildJsonObject {
        put("type", "team")
        put("id", snapshot.teamId.toString())
        put("name", snapshot.name)
        put("activeIncidents", Json.parseToJsonElement(snapshots.encode(snapshot.activeIncidents)))
    }.toString()

    fun decode(source: String): TeamSnapshot {
        val payload = jsonObject(source, "type", "id", "name", "activeIncidents")
        require(payload.string("type") == "team") { "Ожидается снимок типа team." }
        return TeamSnapshot(
            parseUuid(payload.string("id")),
            payload.string("name"),
            snapshots.decode(payload.getValue("activeIncidents").toString()),
        )
    }
}

internal fun jsonObject(source: String, vararg fields: String, optionalFields: Set<String> = emptySet()): JsonObject {
    val payload = Json.parseToJsonElement(source) as? JsonObject
        ?: throw IllegalArgumentException("Ожидается объект JSON.")
    require(payload.keys - optionalFields == fields.toSet()) { "Ожидаемые поля: ${fields.joinToString()}." }
    return payload
}

internal fun JsonObject.string(key: String): String =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: throw IllegalArgumentException("Для поля $key нужна строка.")

internal fun parseUuid(source: String): UUID = UUID.fromString(source).also {
    require(it.toString().equals(source, ignoreCase = true)) { "Некорректный UUID." }
}
