package com.shomer.messages.ui

/** A successful picker result alone does not make the file readable after restart. */
internal fun keepCustomTone(requestRead: () -> Unit, hasRead: () -> Boolean): Boolean {
    try {
        if (hasRead()) return true
        requestRead()
        return hasRead()
    } catch (_: RuntimeException) {
        return false
    }
}
