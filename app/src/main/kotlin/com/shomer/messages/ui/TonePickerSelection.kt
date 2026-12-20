package com.shomer.messages.ui

internal data class TonePickerSelection(val index: Int, val retainUnlisted: Boolean)

internal fun tonePickerSelection(rows: List<String>, current: String): TonePickerSelection {
    val index = rows.indexOf(current)
    return if (index >= 0) TonePickerSelection(index, false)
    else TonePickerSelection(minOf(3, rows.size), true)
}

internal fun tonePickerValue(rows: List<String>, selected: Int, current: String): String =
    rows.getOrElse(selected) { current }
