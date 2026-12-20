package com.shomer.messages.ui

/** A thread endpoint shortcut belongs to its physical down and the same viewport intent. */
internal class ThreadBoundaryJumpPress {
    private var pending: Pair<KeypadPressIdentity, Long>? = null

    fun down(key: KeypadPressIdentity, navigation: Long) {
        pending = key to navigation
    }

    fun up(key: KeypadPressIdentity, navigation: Long, canceled: Boolean): Boolean {
        val press = pending ?: return false
        if (press.first != key) return false
        cancel()
        return !canceled && press.second == navigation
    }

    fun cancel() {
        pending = null
    }
}
