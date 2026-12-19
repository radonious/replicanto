package io.github.radonious.replicanto.sync

import io.github.radonious.replicanto.GCounter
import io.github.radonious.replicanto.GSet
import io.github.radonious.replicanto.LwwRegister
import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.PnCounter
import io.github.radonious.replicanto.ReplicatedText
import kotlinx.serialization.KSerializer

/** Открывает OR-Set с сериализатором, зарегистрированным для типа [id]. */
public fun <E> PeerSync.orSet(id: SyncObjectId, elements: KSerializer<E>): SyncOrSet<E> =
    SyncOrSet(access(id, CrdtType.OR_SET, elements))

/** Открывает G-Set с сериализатором, зарегистрированным для типа [id]. */
public fun <E> PeerSync.gSet(id: SyncObjectId, elements: KSerializer<E>): SyncGSet<E> =
    SyncGSet(access(id, CrdtType.G_SET, elements))

/** Открывает счётчик прибавлений. */
public fun PeerSync.gCounter(id: SyncObjectId): SyncGCounter = SyncGCounter(access(id, CrdtType.G_COUNTER))

/** Открывает счётчик прибавлений и вычитаний. */
public fun PeerSync.pnCounter(id: SyncObjectId): SyncPnCounter = SyncPnCounter(access(id, CrdtType.PN_COUNTER))

/** Открывает LWW-Register с сериализатором, зарегистрированным для типа [id]. */
public fun <E> PeerSync.lwwRegister(id: SyncObjectId, values: KSerializer<E>): SyncLwwRegister<E> =
    SyncLwwRegister(access(id, CrdtType.LWW_REGISTER, values))

/** Открывает реплицируемый текст. */
public fun PeerSync.text(id: SyncObjectId): SyncText = SyncText(access(id, CrdtType.TEXT))

/** Ссылка на OR-Set в хранилище реплики. Каждая операция изменения атомарна. */
public class SyncOrSet<E> internal constructor(private val access: SyncCrdtAccess<OrSet<E>>) {
    /** Адрес объекта для обмена. */
    public val id: SyncObjectId get() = access.id

    /** Добавляет элемент со свежей меткой локальной реплики. */
    public fun add(element: E): Unit = access.update { it.add(element) }

    /** Удаляет наблюдавшиеся добавления элемента. */
    public fun remove(element: E): Unit = access.update { it.remove(element) }

    /** Возвращает видимое множество из текущего снимка. */
    public fun read(): Set<E> = access.read(OrSet<E>::read)
}

/** Ссылка на растущее множество в хранилище реплики. */
public class SyncGSet<E> internal constructor(private val access: SyncCrdtAccess<GSet<E>>) {
    /** Адрес объекта для обмена. */
    public val id: SyncObjectId get() = access.id

    /** Атомарно добавляет элемент. */
    public fun add(element: E): Unit = access.update { it.add(element) }

    /** Возвращает видимое множество из текущего снимка. */
    public fun read(): Set<E> = access.read(GSet<E>::read)
}

/** Ссылка на растущий счётчик в хранилище реплики. */
public class SyncGCounter internal constructor(private val access: SyncCrdtAccess<GCounter>) {
    /** Адрес объекта для обмена. */
    public val id: SyncObjectId get() = access.id

    /** Атомарно увеличивает счётчик на [amount]. */
    public fun increment(amount: Long): Unit = access.update { it.increment(amount) }

    /** Возвращает текущее значение. */
    public fun read(): Long = access.read(GCounter::read)
}

/** Ссылка на счётчик прибавлений и вычитаний в хранилище реплики. */
public class SyncPnCounter internal constructor(private val access: SyncCrdtAccess<PnCounter>) {
    /** Адрес объекта для обмена. */
    public val id: SyncObjectId get() = access.id

    /** Атомарно увеличивает счётчик на [amount]. */
    public fun increment(amount: Long): Unit = access.update { it.increment(amount) }

    /** Атомарно уменьшает счётчик на [amount]. */
    public fun decrement(amount: Long): Unit = access.update { it.decrement(amount) }

    /** Возвращает текущее значение. */
    public fun read(): Long = access.read(PnCounter::read)
}

/** Ссылка на LWW-Register в хранилище реплики. */
public class SyncLwwRegister<E> internal constructor(private val access: SyncCrdtAccess<LwwRegister<E>>) {
    /** Адрес объекта для обмена. */
    public val id: SyncObjectId get() = access.id

    /** Атомарно записывает значение с новой логической меткой. */
    public fun write(value: E): Unit = access.update { it.write(value) }

    /** Возвращает последнее видимое значение или null, если регистр пуст. */
    public fun read(): E? = access.read(LwwRegister<E>::read)
}

/** Ссылка на реплицируемый текст в хранилище реплики. Индексы задаются в кодовых точках Unicode. */
public class SyncText internal constructor(private val access: SyncCrdtAccess<ReplicatedText>) {
    /** Адрес объекта для обмена. */
    public val id: SyncObjectId get() = access.id

    /** Атомарно вставляет текст перед позицией [index]. */
    public fun insert(index: Int, text: String): Unit = access.update { it.insert(index, text) }

    /** Атомарно удаляет диапазон от [from] включительно до [until] исключительно. */
    public fun remove(from: Int, until: Int): Unit = access.update { it.remove(from, until) }

    /** Атомарно заменяет диапазон от [from] включительно до [until] исключительно. */
    public fun replace(from: Int, until: Int, text: String): Unit = access.update { it.replace(from, until, text) }

    /** Возвращает текущий видимый текст. */
    public fun read(): String = access.read(ReplicatedText::read)
}

internal class SyncCrdtAccess<C>(
    private val sync: PeerSync,
    val id: SyncObjectId,
    private val codec: TypedSyncCodec<C, *, *>,
) {
    fun <V> read(project: (C) -> V): V = project(codec.restore(sync.readLocal(id), sync.replicaId))

    fun update(edit: (C) -> Unit) {
        sync.updateLocal(id) { previous ->
            val state = codec.restore(previous, sync.replicaId)
            edit(state)
            codec.encodeCanonicalSnapshot(state)
        }
    }
}

private fun <C> PeerSync.access(id: SyncObjectId, kind: CrdtType, serializer: KSerializer<*>? = null): SyncCrdtAccess<C> {
    val registered = codec(id)
    require(registered is TypedSyncCodec<*, *, *> && registered.kind == kind && registered.serializer == serializer) {
        "Кодек типа ${id.type} не соответствует $kind или переданному сериализатору."
    }
    @Suppress("UNCHECKED_CAST")
    return SyncCrdtAccess(this, id, registered as TypedSyncCodec<C, *, *>)
}
