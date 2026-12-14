package com.shomer.messages.ui

/** The caller decides how to recover if Android declines this explicit dialer launch. */
internal fun attemptElementDial(launch: () -> Unit, unavailable: () -> Unit) {
    try {
        launch()
    } catch (_: Exception) {
        unavailable()
    }
}
