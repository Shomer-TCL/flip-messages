package com.shomer.messages.ui

/** Exact physical press identity; the current view/window/action is checked separately. */
internal data class KeypadPressIdentity(val code: Int, val device: Int, val downTime: Long) {
    fun acceptsRelease(code: Int, device: Int, downTime: Long, canceled: Boolean): Boolean =
        !canceled && this.code == code && this.device == device && this.downTime == downTime
}
