package com.shomer.messages.ui

/** Match a release to one physical press, not just the OK key code. */
internal class VoicePress {
    data class Key(val deviceId: Int, val keyCode: Int, val downTime: Long)
    enum class Release { IGNORE, CONSUME, TAP, ATTACH }

    private var key: Key? = null
    private var holdBegan = false
    private val suppressed = ArrayDeque<Key>()
    val active: Boolean get() = key != null

    fun matches(candidate: Key) = key == candidate

    fun arm(candidate: Key) {
        cancel()
        key = candidate
        holdBegan = false
    }

    fun beginHold(candidate: Key): Boolean {
        if (!matches(candidate) || holdBegan) return false
        holdBegan = true
        return true
    }

    fun isSuppressed(candidate: Key) = candidate in suppressed

    fun cancel() {
        key?.let {
            suppressed.addLast(it)
            while (suppressed.size > 4) suppressed.removeFirst()
        }
        key = null
        holdBegan = false
    }

    fun release(candidate: Key, eventTime: Long, valid: Boolean): Release {
        if (!matches(candidate)) {
            return if (isSuppressed(candidate)) Release.CONSUME else Release.IGNORE
        }
        val wasHeld = holdBegan
        key = null
        holdBegan = false
        // Keep duplicate key-up, e.g. a second firmware event, from becoming a click.
        suppressed.addLast(candidate)
        while (suppressed.size > 4) suppressed.removeFirst()
        if (!valid || eventTime < candidate.downTime) return Release.CONSUME
        val duration = eventTime - candidate.downTime
        return when {
            wasHeld && duration >= HOLD_DELAY_MS -> Release.ATTACH
            !wasHeld && duration < HOLD_DELAY_MS -> Release.TAP
            else -> Release.CONSUME
        }
    }

    companion object {
        const val HOLD_DELAY_MS = 350L
    }
}
