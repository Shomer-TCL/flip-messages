package com.shomer.messages.ui.settings

/** The label and action target were rendered together; do not retarget a moved click. */
internal data class BoundSettingsRow<T>(val target: T, val title: String, val subtitle: String)

internal fun <T> currentBoundSettingsRow(rows: List<T>, position: Int, rendered: T): T? =
    rows.getOrNull(position)?.takeIf { it == rendered }
