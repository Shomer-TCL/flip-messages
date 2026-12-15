package com.shomer.messages.ui

/** Layout and focus from recreation belong to the same one-shot inbox restore. */
internal class InboxViewportRestore<T : Any> {
    data class Snapshot<T>(val layout: T, val focusedConversationId: Long)

    private var pending: Snapshot<T>? = null

    fun remember(layout: T?, focusedConversationId: Long) {
        pending = layout?.let { Snapshot(it, focusedConversationId) }
    }

    fun discard() {
        pending = null
    }

    fun takeWhenReady(ready: Boolean): Snapshot<T>? {
        if (!ready) return null
        return pending.also { pending = null }
    }
}
