package io.github.radonious.replicanto

import kotlinx.serialization.Serializable

/**
 * Реплицируемая последовательность текста с обменом полными снимками и дельтами.
 * Индексы отсчитываются в кодовых точках Unicode. Каждый писатель использует
 * свой ID и восстанавливает последний снимок перед продолжением записи под прежним ID.
 * Удалённые узлы хранятся как опорные позиции для поздних вставок.
 */
public class ReplicatedText(private val replicaId: String) {
    private val entries = mutableMapOf<TextId, TextEntry>()
    private val removed = mutableSetOf<TextId>()
    private var clock = 0L

    init {
        require(replicaId.isNotBlank()) { "Replica ID must not be blank." }
    }

    /** Вставляет текст перед кодовой точкой с индексом [index] или в конец. */
    public fun insert(index: Int, text: String): Unit {
        val visible = visibleEntries()
        require(index in 0..visible.size) { "Insert index is out of bounds." }
        insertAfter(visible.getOrNull(index - 1)?.id, validatedSymbols(text))
    }

    /** Удаляет видимые кодовые точки в диапазоне от [from] до [until], не включая конец. */
    public fun remove(from: Int, until: Int): Unit {
        val visible = visibleEntries()
        require(from in 0..until && until <= visible.size) { "Remove range is out of bounds." }
        for (entry in visible.subList(from, until)) removed.add(entry.id)
    }

    /**
     * Заменяет диапазон кодовых точек [from, until) за один вызов.
     * Новые символы получают новые идентификаторы даже при совпадении текста.
     * При ошибке проверки диапазона, текста или счётчика состояние сохраняется.
     */
    public fun replace(from: Int, until: Int, text: String): Unit {
        val visible = visibleEntries()
        require(from in 0..until && until <= visible.size) { "Replace range is out of bounds." }
        val symbols = validatedSymbols(text)
        for (entry in visible.subList(from, until)) removed.add(entry.id)
        insertAfter(visible.getOrNull(from - 1)?.id, symbols)
    }

    private fun validatedSymbols(text: String): List<String> {
        val symbols = text.splitCodePoints()
        check(symbols.size.toLong() <= Long.MAX_VALUE - clock) { "Text clock is exhausted." }
        return symbols
    }

    private fun insertAfter(anchor: TextId?, symbols: List<String>) {
        var previous = anchor
        for (symbol in symbols) {
            val id = TextId(++clock, replicaId)
            entries[id] = TextEntry(id, previous, symbol)
            previous = id
        }
    }

    /** Собирает видимый текст. */
    public fun read(): String = visibleEntries().joinToString("") { it.symbol }

    /** Копирует вставки, опорные связи и метки удаления. */
    public fun snapshot(): ReplicatedTextSnapshot = ReplicatedTextSnapshot(entries.values.toSet(), removed.toSet())

    /** Сливает полный снимок, сохраняя наблюдавшиеся вставки и удаления. */
    public fun merge(snapshot: ReplicatedTextSnapshot): Unit {
        val incoming = snapshot.entries.indexById()
        val removals = snapshot.removed.toSet()
        requireCompleteTextState(incoming, removals)
        validateConflicts(incoming)
        mergeEntries(incoming, removals)
    }

    /**
     * Возвращает новые вставки и метки удаления относительно подтверждённого снимка [base].
     *
     * @throws IllegalArgumentException если [base] неполон или не входит в текущее состояние.
     */
    public fun deltaSince(base: ReplicatedTextSnapshot): ReplicatedTextDelta {
        val known = base.entries.indexById()
        val knownRemovals = base.removed.toSet()
        requireCompleteTextState(known, knownRemovals)
        require(known.all { (id, entry) -> entries[id] == entry } && removed.containsAll(knownRemovals)) {
            "The acknowledged snapshot must be a subset of the local state."
        }
        return ReplicatedTextDelta(entries.filterKeys { it !in known }.values.toSet(), removed - knownRemovals)
    }

    /**
     * Сливает дельту. Возвращает false без изменений, если отсутствует опора для вставки
     * или удаляемая кодовая точка. В этом случае можно восстановить состояние полным снимком.
     *
     * @throws IllegalArgumentException если одному идентификатору соответствуют разные вставки.
     */
    public fun mergeDelta(delta: ReplicatedTextDelta): Boolean {
        val incoming = delta.entries.indexById()
        val removals = delta.removed.toSet()
        validateConflicts(incoming)
        if (removals.any { it !in incoming && it !in entries }) return false
        if (incoming.values.any { it.previous != null && it.previous !in incoming && it.previous !in entries }) {
            return false
        }
        mergeEntries(incoming, removals)
        return true
    }

    private fun validateConflicts(incoming: Map<TextId, TextEntry>) {
        for ((id, entry) in incoming) {
            require(entries[id]?.let { it == entry } != false) { "Conflicting text entries for the same ID." }
        }
    }

    private fun mergeEntries(incoming: Map<TextId, TextEntry>, removals: Set<TextId>) {
        entries.putAll(incoming)
        removed.addAll(removals)
        clock = maxOf(clock, incoming.keys.maxOfOrNull { it.clock } ?: 0L)
    }

    private fun visibleEntries(): List<TextEntry> {
        val children = entries.values.groupBy { it.previous }
        val descending = compareByDescending<TextEntry> { it.id.clock }.thenByDescending { it.id.replicaId }
        val pending = ArrayDeque<TextEntry>()
        children[null].orEmpty().sortedWith(descending).asReversed().forEach(pending::addLast)
        return buildList {
            while (pending.isNotEmpty()) {
                val entry = pending.removeLast()
                if (entry.id !in removed) add(entry)
                children[entry.id].orEmpty().sortedWith(descending).asReversed().forEach(pending::addLast)
            }
        }
    }
}

/** Полный снимок текста с вставленными кодовыми точками и метками удаления. */
@Serializable
public data class ReplicatedTextSnapshot(public val entries: Set<TextEntry>, public val removed: Set<TextId>)

/** Новые вставки и метки удаления. Опорная или удаляемая позиция может быть известна по снимку. */
@Serializable
public data class ReplicatedTextDelta(public val entries: Set<TextEntry>, public val removed: Set<TextId>)

/** Идентификатор вставленной кодовой точки из логического номера и ID реплики. */
@Serializable
public data class TextId(public val clock: Long, public val replicaId: String) {
    init {
        require(clock > 0 && replicaId.isNotBlank()) { "Text IDs require a positive clock and replica ID." }
    }
}

/** Кодовая точка с идентификатором и ссылкой на предыдущую позицию. */
@Serializable
public data class TextEntry(public val id: TextId, public val previous: TextId?, public val symbol: String) {
    init {
        require(previous == null || previous.clock < id.clock) { "A text anchor must have an earlier clock." }
        require(symbol.splitCodePoints().size == 1) { "A text entry must contain one Unicode code point." }
    }
}

private fun Set<TextEntry>.indexById(): Map<TextId, TextEntry> {
    val indexed = associateBy { it.id }
    require(indexed.size == size) { "Each text ID must identify one insertion." }
    return indexed
}

private fun requireCompleteTextState(entries: Map<TextId, TextEntry>, removed: Set<TextId>) {
    require(entries.keys.containsAll(removed)) { "Text snapshot is missing a removed entry." }
    require(entries.values.all { it.previous == null || it.previous in entries }) {
        "Text snapshot is missing an anchor."
    }
}

private fun String.splitCodePoints(): List<String> = buildList {
    var offset = 0
    while (offset < length) {
        val start = offset++
        val char = this@splitCodePoints[start]
        if (char.isHighSurrogate()) {
            require(offset < length && this@splitCodePoints[offset].isLowSurrogate()) { "Unpaired high surrogate." }
            offset++
        } else {
            require(!char.isLowSurrogate()) { "Unpaired low surrogate." }
        }
        add(this@splitCodePoints.substring(start, offset))
    }
}
