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
    const val MAX_QUERY_CHARS = 512
    const val MAX_QUERY_TERMS = 32
    const val LIVE_DEBOUNCE_MS = 200L
    const val TITLE_PAGE_SIZE = 128
    const val TITLE_RESULT_LIMIT = 100
    const val BODY_RESULT_LIMIT = 100

    /** Only prefilter ASCII terms without the display-title member separator.
     * SQLite cannot perform Kotlin's Unicode case-insensitive comparison. */
    fun coarseTitleQuery(term: String): String =
        term.takeIf { it.none { ch -> ch !in ' '..'~' || ch == ',' } }.orEmpty()

    /** Reject the whole query rather than silently searching a truncated phrase. */
    fun prefixQuery(query: String): String? {
        if (query.length > MAX_QUERY_CHARS) return null
        val terms = ftsToken.findAll(query).take(MAX_QUERY_TERMS + 1).toList()
        if (terms.size > MAX_QUERY_TERMS) return null
        return terms.joinToString(" ") { "\"${it.value}*\"" }
    }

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
