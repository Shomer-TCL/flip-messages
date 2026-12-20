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

/** One native seek at a time; keypad deltas during it compose at the latest target. */
internal class AudioSeekQueue(start: Int = 0) {
    private var desired = AudioPosition(start)
    private var active: Int? = null

    fun shift(delta: Int, current: Int? = null, duration: Int? = null): Int? {
        if (current != null && active == null) desired = AudioPosition(current)
        desired.shift(delta)
        if (duration == null) return null
        clamp(duration)
        return if (active == null) beginUnlessAt(current, duration) else null
    }

    fun prepared(duration: Int): Int? {
        clamp(duration)
        return beginUnlessAt(0, duration)
    }

    fun settled(duration: Int): Int? {
        val completed = active ?: return null
        active = null
        clamp(duration)
        // Compare requested positions, not the approximate decoder landing.
        return beginUnlessAt(completed, duration)
    }

    fun rewind(duration: Int): Int? {
        desired = AudioPosition()
        return if (active == null) beginUnlessAt(null, duration) else null
    }

    fun carry(current: Int?): Int =
        if (active == null && current != null) current.coerceAtLeast(0)
        else desired.target(Int.MAX_VALUE)

    private fun clamp(duration: Int) {
        desired = AudioPosition(desired.target(duration))
    }

    private fun beginUnlessAt(current: Int?, duration: Int): Int? {
        val target = desired.target(duration)
        if (target == current) return null
        active = target
        return target
    }
}
