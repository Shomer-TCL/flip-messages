package com.shomer.messages.ui

import android.os.Bundle

internal data class SavedThreadViewport(
    val convoId: Long,
    val id: Long,
    val date: Long,
    val offset: Int,
    val scrollMode: Boolean
)

private const val KEY = "stable_thread_viewport"

internal fun readSavedThreadViewport(state: Bundle, convoId: Long): SavedThreadViewport? {
    val value = state.getBundle(KEY) ?: return null
    val target = value.getLong("convo", -1L)
    val id = value.getLong("id", -1L)
    val date = value.getLong("date", -1L)
    if (target != convoId || id <= 0 || date < 0) return null
    return SavedThreadViewport(target, id, date, value.getInt("top"), value.getBoolean("scroll"))
}

internal fun writeSavedThreadViewport(state: Bundle, value: SavedThreadViewport) {
    state.putBundle(KEY, Bundle().apply {
        putLong("convo", value.convoId)
        putLong("id", value.id)
        putLong("date", value.date)
        putInt("top", value.offset)
        putBoolean("scroll", value.scrollMode)
    })
}
