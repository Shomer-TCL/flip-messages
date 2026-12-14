package com.shomer.messages.ui

/** A thread endpoint shortcut belongs to its physical down and the same viewport intent. */
internal class ThreadBoundaryJumpPress {
    private var pending: Pair<KeypadPressIdentity, Long>? = null

    fun down(key: KeypadPressIdentity, navigation: Long) {
        pending = key to navigation
    }

    fun up(key: KeypadPressIdentity, navigation: Long, canceled: Boolean): Boolean {
        val press = pending
        cancel()
        return press != null && press.second == navigation &&
            press.first.acceptsRelease(key.code, key.device, key.downTime, canceled)
    }

    fun cancel() {
        pending = null
    }
}
