package com.shomer.messages.ui

/** A deferred keypad handoff belongs to the exact recipient text and picker mode. */
internal class RecipientSuggestionEntry {
    private data class Query(val text: String, val picking: Boolean)
    private var pending: Query? = null

    fun request(text: String, picking: Boolean) {
        pending = Query(text, picking)
    }

    fun retainFor(text: String, picking: Boolean) {
        if (pending != Query(text, picking)) clear()
    }

    fun consume(text: String, picking: Boolean): Boolean {
        val matches = pending == Query(text, picking)
        clear()
        return matches
    }

    fun clear() {
        pending = null
    }
}
