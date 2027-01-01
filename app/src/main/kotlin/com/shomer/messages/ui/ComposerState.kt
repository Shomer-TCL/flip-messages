package com.shomer.messages.ui

import java.io.InputStream
import java.io.OutputStream

internal class AttachmentLimitExceeded : java.io.IOException("Attachment exceeds the allowed size")

internal fun copyWithinLimit(input: InputStream, output: OutputStream, limit: Long, checkActive: () -> Unit = {}): Long {
    var total = 0L
    val buffer = ByteArray(16 * 1024)
    while (true) {
        checkActive()
        val n = input.read(buffer)
        if (n < 0) return total
        if (n.toLong() > limit - total) throw AttachmentLimitExceeded()
        output.write(buffer, 0, n)
        total += n
    }
}

/** The existing draft may change while a queue write finishes; never clear new work. */
internal fun <T> removeSubmitted(current: MutableList<T>, submitted: List<T>) {
    submitted.forEach { current.remove(it) }
}
