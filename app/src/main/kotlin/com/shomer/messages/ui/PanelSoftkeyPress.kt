package com.shomer.messages.ui

/** A panel action belongs to one fresh press in the current window and action state. */
internal class PanelSoftkeyPress {
    private var pending: KeypadPressIdentity? = null

    fun down(key: KeypadPressIdentity, repeatCount: Int, available: Boolean) {
        if (repeatCount == 0) pending = key.takeIf { available }
    }

    fun up(key: KeypadPressIdentity, canceled: Boolean, available: Boolean): Boolean {
        if (key != pending) return false
        clear()
        return !canceled && available
    }

    fun clear() { pending = null }
}
