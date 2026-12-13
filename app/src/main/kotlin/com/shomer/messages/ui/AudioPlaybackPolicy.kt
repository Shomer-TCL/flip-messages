package com.shomer.messages.ui

/** Requests from the main looper revoke both decoder and UI callbacks from the prior generation. */
internal class AudioGeneration {
    private var token = 0L
    private var closed = false

    @Synchronized fun next(): Long? = if (closed) null else ++token
    @Synchronized fun current(): Long? = token.takeIf { !closed && it != 0L }
    @Synchronized fun owns(candidate: Long): Boolean = !closed && token == candidate && candidate != 0L
    @Synchronized fun close(): Boolean {
        if (closed) return false
        closed = true
        return true
    }
}

internal class AudioPosition(start: Int = 0) {
    private var desired = start.toLong().coerceAtLeast(0L)
    fun shift(delta: Int) {
        desired = (desired + delta).coerceIn(0, Int.MAX_VALUE.toLong())
    }
    fun target(duration: Int): Int = desired.coerceAtMost(duration.coerceAtLeast(0).toLong()).toInt()
}
