package io.github.radonious.replicanto.editor

import io.github.radonious.replicanto.CrdtSnapshotJson
import io.github.radonious.replicanto.ReplicatedText

/**
 * Сеанс редактирования одной заметки. Платформа сохраняет устойчивый ID и передаёт
 * последний локальный JSON при запуске. Функция сохранения завершает запись атомарно
 * либо выбрасывает исключение. Вызывающий код последовательно выполняет операции.
 */
public class OfflineTextSession @Throws(IllegalArgumentException::class, IllegalStateException::class) constructor(
    private val replicaId: String,
    saved: String?,
    private val persist: (String) -> Unit,
) {
    /** Создаёт временную копию. Сохраните её снимок перед публикацией изменений в интерфейсе. */
    @Throws(IllegalArgumentException::class, IllegalStateException::class)
    public constructor(replicaId: String, saved: String?) : this(replicaId, saved, {})

    private val codec = CrdtSnapshotJson.text()
    private var state = ReplicatedText(replicaId).apply {
        if (saved != null) merge(codec.decode(saved))
    }

    /** Возвращает текущий видимый текст. */
    public fun read(): String = state.read()

    /** Вставляет текст и сохраняет локальный снимок. */
    @Throws(IllegalArgumentException::class, IllegalStateException::class)
    public fun insert(index: Int, text: String): Unit = change { it.insert(index, text) }

    /** Удаляет диапазон кодовых точек и сохраняет локальный снимок. */
    @Throws(IllegalArgumentException::class, IllegalStateException::class)
    public fun remove(from: Int, until: Int): Unit = change { it.remove(from, until) }

    /** Заменяет диапазон кодовых точек и сохраняет локальный снимок одним действием. */
    @Throws(IllegalArgumentException::class, IllegalStateException::class)
    public fun replace(from: Int, until: Int, text: String): Unit = change { it.replace(from, until, text) }

    /** Возвращает снимок для одного цикла обмена с сервером. */
    public fun snapshot(): String = codec.encode(state.snapshot())

    /** Сливает ответ сервера с локальными правками, появившимися во время обмена. */
    @Throws(IllegalArgumentException::class, IllegalStateException::class)
    public fun receive(source: String): Unit = change { it.merge(codec.decode(source)) }

    private fun change(update: (ReplicatedText) -> Unit) {
        val next = ReplicatedText(replicaId)
        next.merge(state.snapshot())
        update(next)
        persist(codec.encode(next.snapshot()))
        state = next
    }
}
