package com.shomer.messages.ui

/** Own a bar-reveal press separately from a keypad's synthetic MENU echo. */
internal class MediaBarsPress {
    private var reveal: KeypadPressIdentity? = null
    private var echo: KeypadPressIdentity? = null
    private var revealAt: Long? = null

    fun down(
        key: KeypadPressIdentity, time: Long, repeat: Boolean, barsWereHidden: Boolean,
        revealOnly: Boolean, menu: Boolean,
    ): Boolean {
        if (key == reveal || key == echo) return true
        if (repeat) return false
        if (barsWereHidden && revealOnly) {
            reveal = key
            revealAt = time
            return true
        }
        if (menu && revealAt?.let { time >= it && time - it < 400L } == true) {
            echo = key
            return true
        }
        return false
    }

    fun up(key: KeypadPressIdentity): Boolean {
        return when (key) {
            reveal -> { reveal = null; true }
            echo -> { echo = null; true }
            else -> false
        }
    }

    fun cancel() {
        reveal = null
        echo = null
        revealAt = null
    }
}
