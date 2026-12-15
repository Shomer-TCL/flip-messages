package com.shomer.messages.ui

/** Cell selection belongs to one visible row within one of the modal's pages. */
internal data class EmojiPressTarget(val page: Long, val row: Int? = null)

internal class EmojiPickerPress {
    private val physical = PanelSoftkeyPress()
    private var captured: EmojiPressTarget? = null

    fun down(key: KeypadPressIdentity, repeat: Int, target: EmojiPressTarget?) {
        if (repeat == 0) captured = target
        physical.down(key, repeat, target != null)
    }

    fun up(key: KeypadPressIdentity, canceled: Boolean, target: EmojiPressTarget?): Boolean =
        physical.up(key, canceled, target != null && captured == target)

    fun clear() {
        captured = null
        physical.clear()
    }
}

internal data class EmojiSelection(val start: Int, val end: Int) {
    fun caretAfterReplacement(oldLength: Int, newLength: Int): Int {
        val inserted = (newLength - (oldLength - (end - start))).coerceAtLeast(0)
        return (start + inserted).coerceIn(0, newLength)
    }
}

/** Android may expose a selection from caret to anchor instead of start to end. */
internal fun emojiSelection(length: Int, first: Int, second: Int): EmojiSelection {
    val a = (first.takeIf { it >= 0 } ?: second).coerceIn(0, length)
    val b = (second.takeIf { it >= 0 } ?: first).coerceIn(0, length)
    return EmojiSelection(minOf(a, b), maxOf(a, b))
}
