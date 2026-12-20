package com.shomer.messages.data

/** Close the UI's cancellation lane before deciding whether its last request won. */
internal fun beginRestoreFinishing(stopNotAllowed: () -> Unit, cancelled: () -> Boolean): Boolean {
    stopNotAllowed()
    return !cancelled()
}
