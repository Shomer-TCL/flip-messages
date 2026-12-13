package com.shomer.messages.data

import kotlinx.coroutines.CancellationException

/** A scan is complete only when the top-level cursor finished without error. */
class PhoneImportResult(val smsComplete: Boolean, val mmsComplete: Boolean) {
    val complete get() = smsComplete && mmsComplete

    fun requireComplete(): PhoneImportResult {
        check(complete) { "Phone message import incomplete" }
        return this
    }
}

internal suspend fun scanPhoneStore(scan: suspend () -> Unit): Boolean = try {
    scan()
    true
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    false
}
