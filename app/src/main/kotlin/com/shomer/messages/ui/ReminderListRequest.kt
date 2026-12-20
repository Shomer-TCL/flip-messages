package com.shomer.messages.ui

/** Latest screen-owned candidate for an asynchronous Reminder list. Main-thread only. */
internal class ReminderListRequest {
    private var owner: Any? = null
    private var cancel: (() -> Unit)? = null

    fun begin(): Any {
        invalidate()
        return Any().also { owner = it }
    }

    fun attach(token: Any, onCancel: () -> Unit) {
        if (owner === token) cancel = onCancel else onCancel()
    }

    fun canPresent(token: Any, started: Boolean): Boolean = owner === token && started

    fun finish(token: Any) {
        if (owner !== token) return
        owner = null
        cancel = null
    }

    fun invalidate() {
        val previousCancel = cancel
        owner = null
        cancel = null
        previousCancel?.invoke()
    }
}
