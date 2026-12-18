package io.github.radonious.replicanto

import kotlin.jvm.JvmStatic
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** Кодирует полный снимок или дельту CRDT с идентификатором формата и версией. */
public class CrdtSnapshotJson<S> private constructor(
    private val format: String,
    stateSerializer: KSerializer<S>,
) {
    private val serializer = Envelope.serializer(stateSerializer)

    /** Сериализует снимок или дельту в JSON. */
    public fun encode(snapshot: S): String = Json.encodeToString(serializer, Envelope(format, 1, snapshot))

    /** Читает снимок или дельту ожидаемого типа и версии. */
    public fun decode(source: String): S {
        val envelope = Json.decodeFromString(serializer, source)
        require(envelope.format == format && envelope.version == 1) { "Unsupported CRDT format or version." }
        return envelope.state
    }

    public companion object {
        /** Создаёт кодек дельты OR-Set. Формат полного снимка OR-Set остаётся прежним. */
        @JvmStatic
        public fun <E> orSetDelta(elementSerializer: KSerializer<E>): CrdtSnapshotJson<OrSetDelta<E>> =
            CrdtSnapshotJson("or-set-delta", OrSetDelta.serializer(elementSerializer))

        /** Создаёт кодек дельты строкового OR-Set. */
        @JvmStatic
        public fun orSetDeltaForStrings(): CrdtSnapshotJson<OrSetDelta<String>> = orSetDelta(String.serializer())

        /** Создаёт кодек полного снимка G-Set. */
        @JvmStatic
        public fun <E> gSet(elementSerializer: KSerializer<E>): CrdtSnapshotJson<GSetSnapshot<E>> =
            CrdtSnapshotJson("g-set", GSetSnapshot.serializer(elementSerializer))

        /** Создаёт кодек G-Set со строковыми элементами. */
        @JvmStatic
        public fun gSetForStrings(): CrdtSnapshotJson<GSetSnapshot<String>> = gSet(String.serializer())

        /** Создаёт кодек дельты G-Set. */
        @JvmStatic
        public fun <E> gSetDelta(elementSerializer: KSerializer<E>): CrdtSnapshotJson<GSetDelta<E>> =
            CrdtSnapshotJson("g-set-delta", GSetDelta.serializer(elementSerializer))

        /** Создаёт кодек дельты строкового G-Set. */
        @JvmStatic
        public fun gSetDeltaForStrings(): CrdtSnapshotJson<GSetDelta<String>> = gSetDelta(String.serializer())

        /** Создаёт кодек полного снимка G-Counter. */
        @JvmStatic
        public fun gCounter(): CrdtSnapshotJson<GCounterSnapshot> = CrdtSnapshotJson("g-counter", GCounterSnapshot.serializer())

        /** Создаёт кодек дельты G-Counter. */
        @JvmStatic
        public fun gCounterDelta(): CrdtSnapshotJson<GCounterDelta> =
            CrdtSnapshotJson("g-counter-delta", GCounterDelta.serializer())

        /** Создаёт кодек полного снимка PN-Counter. */
        @JvmStatic
        public fun pnCounter(): CrdtSnapshotJson<PnCounterSnapshot> = CrdtSnapshotJson("pn-counter", PnCounterSnapshot.serializer())

        /** Создаёт кодек дельты PN-Counter. */
        @JvmStatic
        public fun pnCounterDelta(): CrdtSnapshotJson<PnCounterDelta> =
            CrdtSnapshotJson("pn-counter-delta", PnCounterDelta.serializer())

        /** Создаёт кодек полного снимка ReplicatedText. */
        @JvmStatic
        public fun text(): CrdtSnapshotJson<ReplicatedTextSnapshot> =
            CrdtSnapshotJson("replicated-text", ReplicatedTextSnapshot.serializer())

        /** Создаёт кодек дельты ReplicatedText. */
        @JvmStatic
        public fun textDelta(): CrdtSnapshotJson<ReplicatedTextDelta> =
            CrdtSnapshotJson("replicated-text-delta", ReplicatedTextDelta.serializer())

        /** Создаёт кодек полного снимка LWW-Register. */
        @JvmStatic
        public fun <E> lwwRegister(valueSerializer: KSerializer<E>): CrdtSnapshotJson<LwwRegisterSnapshot<E>> =
            CrdtSnapshotJson("lww-register", LwwRegisterSnapshot.serializer(valueSerializer))

        /** Создаёт кодек LWW-Register со строковыми значениями. */
        @JvmStatic
        public fun lwwRegisterForStrings(): CrdtSnapshotJson<LwwRegisterSnapshot<String>> = lwwRegister(String.serializer())

        /** Создаёт кодек дельты LWW-Register. */
        @JvmStatic
        public fun <E> lwwRegisterDelta(valueSerializer: KSerializer<E>): CrdtSnapshotJson<LwwRegisterDelta<E>> =
            CrdtSnapshotJson("lww-register-delta", LwwRegisterDelta.serializer(valueSerializer))

        /** Создаёт кодек дельты LWW-Register со строковыми значениями. */
        @JvmStatic
        public fun lwwRegisterDeltaForStrings(): CrdtSnapshotJson<LwwRegisterDelta<String>> =
            lwwRegisterDelta(String.serializer())
    }

    @Serializable
    private data class Envelope<S>(val format: String, val version: Int, val state: S)
}
