package com.shomer.messages.ui

/** The chooser can return only to the previously read, exact SIM. */
internal data class SimBrowseReturn(val target: SimTarget, val focus: SimRecord?)

internal fun simBrowseReturn(
    previous: SimTarget?, focused: SimRecord?, choseAnother: Boolean, screenActive: Boolean
): SimBrowseReturn? {
    if (previous == null || choseAnother || !screenActive) return null
    return SimBrowseReturn(previous, focused?.takeIf { it.target == previous })
}

/** A changed or ambiguous record should not inherit the user's cursor. */
internal fun simBrowseFocus(rows: List<SimRecord>, previous: SimRecord?): Int? {
    if (previous == null) return null
    val index = rows.indexOf(previous)
    if (index < 0 || index != rows.lastIndexOf(previous)) return null
    if (previous.index != null && rows.count { it.target == previous.target && it.index == previous.index } != 1) return null
    return index
}
