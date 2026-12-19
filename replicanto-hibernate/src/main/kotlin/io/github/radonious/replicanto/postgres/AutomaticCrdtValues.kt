package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.CrdtSnapshotJson
import io.github.radonious.replicanto.GCounter
import io.github.radonious.replicanto.GSet
import io.github.radonious.replicanto.LwwRegister
import io.github.radonious.replicanto.PnCounter
import io.github.radonious.replicanto.ReplicatedText
import io.github.radonious.replicanto.ReplicatedTextDelta
import io.github.radonious.replicanto.ReplicatedTextSnapshot
import io.github.radonious.replicanto.TextEntry
import io.github.radonious.replicanto.TextId
import kotlinx.serialization.json.Json

/** Сохранённый снимок и независимая копия его видимого значения. */
internal data class AutomaticSnapshot(val json: String, val projection: Any?)

internal class AutomaticValueCodec<C, S, V>(
    private val newCrdt: (String) -> C,
    private val codec: CrdtSnapshotJson<S>,
    private val merge: (C, S) -> Unit,
    private val snapshot: (C) -> S,
    private val project: (C) -> V,
    private val value: (Any?) -> V,
    private val edit: (String, C, S, V, V) -> Unit,
) {
    fun initial(replicaId: String, desired: Any?): AutomaticSnapshot {
        val crdt = newCrdt(replicaId)
        val before = project(crdt)
        val after = value(desired)
        if (before != after) edit(replicaId, crdt, snapshot(crdt), before, after)
        return capture(crdt)
    }

    fun empty(replicaId: String): AutomaticSnapshot = capture(newCrdt(replicaId))

    fun decode(replicaId: String, json: String): AutomaticSnapshot = capture(restore(replicaId, codec.decode(json)))

    @Suppress("UNCHECKED_CAST")
    fun fromSnapshot(replicaId: String, state: Any): AutomaticSnapshot = capture(restore(replicaId, state as S))

    fun update(replicaId: String, observed: AutomaticSnapshot, current: AutomaticSnapshot, desired: Any?): AutomaticSnapshot {
        val crdt = restore(replicaId, codec.decode(current.json))
        edit(replicaId, crdt, codec.decode(observed.json), value(observed.projection), value(desired))
        return capture(crdt)
    }

    fun read(value: Any?): V = this.value.invoke(value)

    private fun restore(replicaId: String, state: S): C = newCrdt(replicaId).also { merge(it, state) }

    private fun capture(crdt: C): AutomaticSnapshot = AutomaticSnapshot(codec.encode(snapshot(crdt)), project(crdt))
}

internal fun automaticCodec(kind: CrdtKind): AutomaticValueCodec<*, *, *> = when (kind) {
    CrdtKind.G_COUNTER -> AutomaticValueCodec(
        ::GCounter, CrdtSnapshotJson.gCounter(), GCounter::merge, GCounter::snapshot, GCounter::read, { it as Long },
    ) { _, counter, _, before, after -> counter.increment(Math.subtractExact(after, before)) }
    CrdtKind.PN_COUNTER -> AutomaticValueCodec(
        ::PnCounter, CrdtSnapshotJson.pnCounter(), PnCounter::merge, PnCounter::snapshot, PnCounter::read, { it as Long },
    ) { _, counter, _, before, after ->
        val difference = Math.subtractExact(after, before)
        if (difference >= 0) counter.increment(difference) else counter.decrement(Math.negateExact(difference))
    }
    CrdtKind.G_SET -> AutomaticValueCodec(
        { GSet<String>() }, CrdtSnapshotJson.gSetForStrings(), GSet<String>::merge, GSet<String>::snapshot,
        GSet<String>::read, { raw -> (raw as Set<*>).map { it as String }.toSet() },
    ) { _, set, _, before, after ->
        require(after.containsAll(before)) { "G-Set не поддерживает удаление элементов." }
        (after - before).sorted().forEach(set::add)
    }
    CrdtKind.LWW_REGISTER -> AutomaticValueCodec(
        ::LwwRegister, CrdtSnapshotJson.lwwRegisterForStrings(), LwwRegister<String>::merge,
        LwwRegister<String>::snapshot, LwwRegister<String>::read, { it as String? },
    ) { _, register, _, _, after -> register.write(requireNotNull(after) { "Для LWW-Register требуется строка." }) }
    CrdtKind.REPLICATED_TEXT -> AutomaticValueCodec(
        ::ReplicatedText, CrdtSnapshotJson.text(), ReplicatedText::merge, ReplicatedText::snapshot,
        ReplicatedText::read, { it as String },
    ) { replicaId, text, observed, _, after -> applyObservedTextEdit(replicaId, text, observed, after) }
}

internal fun CrdtKind.parseProjection(value: String?): Any? = when (this) {
    CrdtKind.G_COUNTER, CrdtKind.PN_COUNTER -> checkNotNull(value).toLong()
    CrdtKind.G_SET -> Json.decodeFromString<Set<String>>(checkNotNull(value))
    CrdtKind.LWW_REGISTER -> value
    CrdtKind.REPLICATED_TEXT -> checkNotNull(value)
}

/** Воспроизводит редактирование относительно наблюдавшихся ID, выделяя новые ID из актуального снимка. */
private fun applyObservedTextEdit(replicaId: String, text: ReplicatedText, observed: ReplicatedTextSnapshot, desired: String) {
    val baseline = visibleEntries(observed)
    val previous = baseline.map(TextEntry::symbol)
    val next = codePoints(desired)
    val current = text.snapshot()
    val currentEntries = current.entries.associateBy(TextEntry::id)
    check(observed.entries.all { currentEntries[it.id] == it } && current.removed.containsAll(observed.removed)) {
        "В сохранённом снимке текста отсутствует наблюдавшаяся позиция."
    }
    var clock = current.entries.maxOfOrNull { it.id.clock } ?: 0L
    val retained = retainedPositions(previous, next)
    val retainedOld = retained.values.toSet()
    val removed = baseline.indices.filter { it !in retainedOld }.map { baseline[it].id }.toSet()
    val inserted = linkedSetOf<TextEntry>()
    var anchor: TextId? = null
    for (index in next.indices) {
        val oldIndex = retained[index]
        if (oldIndex != null) {
            anchor = baseline[oldIndex].id
        } else {
            val id = TextId(Math.incrementExact(clock), replicaId)
            clock = id.clock
            inserted.add(TextEntry(id, anchor, next[index]))
            anchor = id
        }
    }
    check(text.mergeDelta(ReplicatedTextDelta(inserted, removed))) {
        "В сохранённом снимке текста отсутствует наблюдавшийся якорь."
    }
}

/** Порядок обхода соответствует последовательности ReplicatedText: новые дочерние позиции раньше старых. */
private fun visibleEntries(snapshot: ReplicatedTextSnapshot): List<TextEntry> {
    val children = snapshot.entries.groupBy(TextEntry::previous)
    val order = compareByDescending<TextEntry> { it.id.clock }.thenByDescending { it.id.replicaId }
    val pending = ArrayDeque<TextEntry>()
    children[null].orEmpty().sortedWith(order).asReversed().forEach(pending::addLast)
    return buildList {
        while (pending.isNotEmpty()) {
            val entry = pending.removeLast()
            if (entry.id !in snapshot.removed) add(entry)
            children[entry.id].orEmpty().sortedWith(order).asReversed().forEach(pending::addLast)
        }
    }
}

private fun codePoints(value: String): List<String> = value.codePoints().toArray().map { point ->
    require(point !in 0xD800..0xDFFF) { "Строка содержит непарный суррогат Unicode." }
    String(Character.toChars(point))
}

/** Возвращает соответствие индексов нового текста сохранившимся индексам старого (LCS, линейная память). */
private fun retainedPositions(before: List<String>, after: List<String>): Map<Int, Int> = buildMap {
    fun lengths(a: IntRange, b: IntRange, reversed: Boolean): IntArray {
        val row = IntArray(b.count() + 1)
        val aIndices = if (reversed) a.reversed() else a
        val bIndices = if (reversed) b.reversed() else b
        for (i in aIndices) {
            var diagonal = 0
            for ((offset, j) in bIndices.withIndex()) {
                val index = offset + 1
                val previous = row[index]
                row[index] = if (before[i] == after[j]) diagonal + 1 else maxOf(row[index], row[index - 1])
                diagonal = previous
            }
        }
        return row
    }
    fun match(aStart: Int, aEnd: Int, bStart: Int, bEnd: Int) {
        var leftA = aStart
        var leftB = bStart
        var rightA = aEnd
        var rightB = bEnd
        while (leftA < rightA && leftB < rightB && before[leftA] == after[leftB]) put(leftB++, leftA++)
        while (leftA < rightA && leftB < rightB && before[rightA - 1] == after[rightB - 1]) put(--rightB, --rightA)
        if (leftA == rightA || leftB == rightB) return
        if (rightA - leftA == 1) {
            (leftB until rightB).firstOrNull { after[it] == before[leftA] }?.let { put(it, leftA) }
            return
        }
        val middle = (leftA + rightA) ushr 1
        val forward = lengths(leftA until middle, leftB until rightB, false)
        val backward = lengths(middle until rightA, leftB until rightB, true)
        val width = rightB - leftB
        val split = (0..width).maxBy { forward[it] + backward[width - it] } + leftB
        match(leftA, middle, leftB, split)
        match(middle, rightA, split, rightB)
    }
    match(0, before.size, 0, after.size)
}
