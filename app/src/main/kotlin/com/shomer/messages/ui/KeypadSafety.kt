package com.shomer.messages.ui

/** Exact physical press identity; the current view/window/action is checked separately. */
internal data class KeypadPressIdentity(val code: Int, val device: Int, val downTime: Long) {
    fun acceptsRelease(code: Int, device: Int, downTime: Long, canceled: Boolean): Boolean =
        !canceled && this.code == code && this.device == device && this.downTime == downTime
}

/** A reader command runs on the matching release, never on a canceled or stray UP. */
internal class ReaderReleaseGate {
    private var owner: KeypadPressIdentity? = null

    fun down(key: KeypadPressIdentity, repeatCount: Int, focused: Boolean = true) {
        if (repeatCount == 0) owner = key.takeIf { focused }
    }

    fun clear() { owner = null }

    fun up(key: KeypadPressIdentity, canceled: Boolean, focused: Boolean): Boolean {
        val pending = owner ?: return false
        // A late release from an older key must not steal the newer press.
        if (!pending.acceptsRelease(key.code, key.device, key.downTime, canceled = false)) return false
        owner = null
        return !canceled && focused
    }
}
