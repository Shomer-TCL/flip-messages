package com.shomer.messages.ui

/** One D-pad handoff or stable-ID restoration at a time, on the UI thread. */
internal class SearchResultFocus {
    data class Ticket internal constructor(val generation: Long, val id: Long)
    private var generation = 0L
    private var enter = false
    var restoreId: Long? = null
        private set
    private var posted: Ticket? = null

    fun enterResults() {
        if (enter) return // Hardware repeats cannot continually restart the layout retry.
        clear()
        enter = true
    }

    fun restore(id: Long) {
        clear()
        restoreId = id
    }

    fun clear() {
        generation++
        posted = null
        enter = false
        restoreId = null
    }

    fun rerender() {
        generation++
        posted = null
    }

    fun pause() {
        rerender()
        enter = false
    }

    fun acquire(firstId: Long?, searchFocused: Boolean, containsId: (Long) -> Boolean): Ticket? {
        if (posted != null || (!enter && restoreId == null)) return null
        val id = restoreId ?: firstId
        if ((enter && !searchFocused) || id == null || !containsId(id)) {
            // An authoritative empty result or absent anchor completes this request.
            clear()
            return null
        }
        return Ticket(generation, id).also { posted = it }
    }

    fun isCurrent(ticket: Ticket): Boolean = posted == ticket

    fun complete(ticket: Ticket) {
        if (isCurrent(ticket)) clear()
    }
}
