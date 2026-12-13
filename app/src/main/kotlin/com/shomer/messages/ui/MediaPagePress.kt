package com.shomer.messages.ui

/** A hardware release belongs to the same press, page, and UI action that owned DOWN. */
internal class MediaPagePress {
    enum class Action { PREVIOUS, NEXT, PLAY_OR_ZOOM, ZOOM_IN, ZOOM_OUT, LEAVE_ZOOM, PAN, SEEK }

    private data class Press(val physical: KeypadPressIdentity, val partId: Long, val action: Action)
    private var current: Press? = null

    fun cancel() { current = null }

    fun owns(code: Int): Boolean = current?.physical?.code == code

    fun down(key: KeypadPressIdentity, partId: Long?, action: Action, repeat: Boolean, active: Boolean): Boolean {
        if (!active || partId == null) {
            cancel()
            return false
        }
        val press = Press(key, partId, action)
        if (!repeat) current = press
        return current == press
    }

    fun up(key: KeypadPressIdentity, partId: Long?, action: Action, canceled: Boolean, active: Boolean): Boolean {
        val press = current?.takeIf { it.physical.code == key.code } ?: return false
        current = null
        return active && press.partId == partId && press.action == action &&
            press.physical.acceptsRelease(key.code, key.device, key.downTime, canceled)
    }
}

/** No selected ID means the conversation-wide gallery, not a failed exact selection. */
internal fun mediaPage(ids: List<Long>, selectedId: Long): Int? =
    if (selectedId > 0) ids.indexOf(selectedId).takeIf { it >= 0 }
    else 0.takeIf { ids.isNotEmpty() }
