package com.shomer.messages.ui

/** Main-thread lifecycle for work completed after input or focus may have moved. */
internal class UiRequestGate {
    private var generation = 0L

    fun next(): Long = ++generation
    fun invalidate() { ++generation }
    fun isCurrent(token: Long): Boolean = token == generation
}

internal object SearchScope {
    private val ftsToken = Regex("[\\p{L}\\p{N}\\p{M}]+")
    fun prefixQuery(query: String): String = ftsToken.findAll(query).joinToString(" ") { "\"${it.value}*\"" }

    fun includes(hidden: Boolean, notes: Boolean, notesEnabled: Boolean, hiddenOnly: Boolean = false): Boolean =
        hidden == hiddenOnly && (!notes || notesEnabled)

    fun <T> visibleHits(
        hits: List<T>,
        allowedConversationIds: Set<Long>,
        conversationId: (T) -> Long,
        messageId: (T) -> Long
    ): List<T> = hits.filter { conversationId(it) in allowedConversationIds }.distinctBy(messageId)
}

/** Resolve deferred focus to its original row, even if content changes position while laying out. */
internal fun stableRowPosition(
    rowId: Long,
    previousPosition: Int,
    count: Int,
    idAt: (Int) -> Long
): Int {
    if (previousPosition in 0 until count && idAt(previousPosition) == rowId) return previousPosition
    return (0 until count).firstOrNull { idAt(it) == rowId } ?: -1
}
