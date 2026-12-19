package io.github.radonious.replicanto.sync

import io.github.radonious.replicanto.CrdtSnapshotJson
import io.github.radonious.replicanto.GCounter
import io.github.radonious.replicanto.GSet
import io.github.radonious.replicanto.LwwRegister
import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetSnapshotJson
import io.github.radonious.replicanto.PnCounter
import io.github.radonious.replicanto.ReplicatedText
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** Кодеки обмена для публичных типов Replicanto. */
public object CrdtSyncCodecs {
    /** Создаёт кодек OR-Set. На всех репликах используйте один формат элемента. */
    @JvmStatic
    public fun <E> orSet(elements: KSerializer<E>): SyncCodec {
        val snapshots = OrSetSnapshotJson(elements)
        return TypedSyncCodec(
            ::OrSet, snapshots::decode, snapshots::encode,
            CrdtSnapshotJson.orSetDelta(elements),
            OrSet<E>::snapshot, OrSet<E>::merge, OrSet<E>::deltaSince, OrSet<E>::mergeDelta,
            setOf("additions", "removedTags"), CrdtType.OR_SET, elements,
        )
    }

    /** Создаёт кодек G-Set. На всех репликах используйте один формат элемента. */
    @JvmStatic
    public fun <E> gSet(elements: KSerializer<E>): SyncCodec =
        codec(
            { GSet<E>() }, CrdtSnapshotJson.gSet(elements), CrdtSnapshotJson.gSetDelta(elements),
            GSet<E>::snapshot, GSet<E>::merge, GSet<E>::deltaSince, GSet<E>::mergeDelta,
            setOf("elements"), CrdtType.G_SET, elements,
        )

    /** Создаёт кодек счётчика прибавлений. */
    @JvmStatic
    public fun gCounter(): SyncCodec =
        codec(
            ::GCounter, CrdtSnapshotJson.gCounter(), CrdtSnapshotJson.gCounterDelta(),
            GCounter::snapshot, GCounter::merge, GCounter::deltaSince, GCounter::mergeDelta, kind = CrdtType.G_COUNTER,
        )

    /** Создаёт кодек счётчика прибавлений и вычитаний. */
    @JvmStatic
    public fun pnCounter(): SyncCodec =
        codec(
            ::PnCounter, CrdtSnapshotJson.pnCounter(), CrdtSnapshotJson.pnCounterDelta(),
            PnCounter::snapshot, PnCounter::merge, PnCounter::deltaSince, PnCounter::mergeDelta, kind = CrdtType.PN_COUNTER,
        )

    /** Создаёт кодек LWW-Register. На всех репликах используйте один формат значения. */
    @JvmStatic
    public fun <E> lwwRegister(values: KSerializer<E>): SyncCodec =
        codec(
            ::LwwRegister, CrdtSnapshotJson.lwwRegister(values), CrdtSnapshotJson.lwwRegisterDelta(values),
            LwwRegister<E>::snapshot, LwwRegister<E>::merge, LwwRegister<E>::deltaSince, LwwRegister<E>::mergeDelta,
            kind = CrdtType.LWW_REGISTER, serializer = values,
        )

    /** Создаёт кодек реплицируемого текста. */
    @JvmStatic
    public fun text(): SyncCodec =
        codec(
            ::ReplicatedText, CrdtSnapshotJson.text(), CrdtSnapshotJson.textDelta(),
            ReplicatedText::snapshot, ReplicatedText::merge, ReplicatedText::deltaSince, ReplicatedText::mergeDelta,
            setOf("entries", "removed"), CrdtType.TEXT,
        )

}

internal enum class CrdtType { OR_SET, G_SET, G_COUNTER, PN_COUNTER, LWW_REGISTER, TEXT }

private const val MERGE_REPLICA = "replicanto-sync"

private fun <C, S, D> codec(
    empty: (String) -> C,
    snapshots: CrdtSnapshotJson<S>,
    deltas: CrdtSnapshotJson<D>,
    snapshot: (C) -> S,
    merge: (C, S) -> Unit,
    deltaSince: (C, S) -> D,
    mergeDelta: (C, D) -> Boolean,
    setFields: Set<String> = emptySet(),
    kind: CrdtType,
    serializer: KSerializer<*>? = null,
): SyncCodec = TypedSyncCodec(empty, snapshots::decode, snapshots::encode, deltas, snapshot, merge, deltaSince, mergeDelta, setFields, kind, serializer)

internal class TypedSyncCodec<C, S, D>(
    private val empty: (String) -> C,
    private val decodeSnapshot: (String) -> S,
    private val encodeSnapshot: (S) -> String,
    private val deltas: CrdtSnapshotJson<D>,
    private val snapshot: (C) -> S,
    private val merge: (C, S) -> Unit,
    private val deltaSince: (C, S) -> D,
    private val mergeDelta: (C, D) -> Boolean,
    private val setFields: Set<String>,
    val kind: CrdtType,
    val serializer: KSerializer<*>?,
) : SyncCodec {
    override fun mergeSnapshots(current: ByteArray?, incoming: ByteArray): ByteArray {
        val state = restore(current)
        merge(state, decodeSnapshot(incoming.decodeToString(throwOnInvalidSequence = true)))
        return encodeCanonicalSnapshot(state)
    }

    override fun deltaBetween(base: ByteArray, current: ByteArray): ByteArray? {
        val state = restore(current)
        val acknowledged = decodeSnapshot(base.decodeToString(throwOnInvalidSequence = true))
        val delta = try {
            deltaSince(state, acknowledged)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return deltas.encode(delta).encodeToByteArray()
    }

    override fun mergeDelta(current: ByteArray, delta: ByteArray): ByteArray? {
        val state = restore(current)
        val decoded = deltas.decode(delta.decodeToString(throwOnInvalidSequence = true))
        if (!mergeDelta(state, decoded)) return null
        return encodeCanonicalSnapshot(state)
    }

    fun restore(source: ByteArray?, replicaId: String = MERGE_REPLICA): C = empty(replicaId).also { state ->
        if (source != null) merge(state, decodeSnapshot(source.decodeToString(throwOnInvalidSequence = true)))
    }

    fun encodeCanonicalSnapshot(state: C): ByteArray {
        // Равные состояния дают одинаковые байты при разном порядке доставки.
        val ordered = orderedJson(Json.parseToJsonElement(encodeSnapshot(snapshot(state)))).jsonObject
        val wrappedState = ordered["state"] as? JsonObject
        val canonical = if (wrappedState == null) {
            orderSets(ordered)
        } else {
            JsonObject(ordered.mapValues { (key, value) -> if (key == "state") orderSets(wrappedState) else value })
        }
        return canonical.toString().encodeToByteArray()
    }

    private fun orderSets(state: JsonObject): JsonObject = JsonObject(state.mapValues { (field, value) ->
        if (field in setFields && value is JsonArray) JsonArray(value.sortedBy(JsonElement::toString)) else value
    })
}

private fun orderedJson(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.toSortedMap().mapValues { orderedJson(it.value) })
    is JsonArray -> JsonArray(value.map(::orderedJson))
    else -> value
}
