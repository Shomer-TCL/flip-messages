package com.shomer.messages.ui

internal data class MediaPickerCell(val generation: Int, val id: Long, val video: Boolean)
internal data class MediaPickerKey(val code: Int, val device: Int, val downTime: Long)

/** One matching key-up may toggle only the exact rendered media cell from key-down. */
internal class MediaPickerActivation {
    private var pressed: Pair<MediaPickerKey, MediaPickerCell>? = null

    fun begin(key: MediaPickerKey, cell: MediaPickerCell?) {
        pressed = cell?.let { key to it }
    }

    fun finish(key: MediaPickerKey, cell: MediaPickerCell?, canceled: Boolean): Boolean {
        val expected = pressed
        clear()
        return !canceled && cell != null && expected == (key to cell)
    }

    fun clear() { pressed = null }
}
