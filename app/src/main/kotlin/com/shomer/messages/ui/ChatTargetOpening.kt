package com.shomer.messages.ui

/** One chooser window owns one asynchronous load. All calls are on the main thread. */
internal class ChatTargetOpening {
    private enum class State { LOADING, READY, CLOSED }
    private var state = State.LOADING
    val isOpen get() = state != State.CLOSED

    fun publish(): Boolean {
        if (state != State.LOADING) return false
        state = State.READY
        return true
    }

    fun close(): Boolean {
        if (!isOpen) return false
        state = State.CLOSED
        return true
    }
}
