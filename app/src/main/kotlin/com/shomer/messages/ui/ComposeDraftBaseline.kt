package com.shomer.messages.ui

import java.nio.ByteBuffer
import java.security.MessageDigest

/** An opaque exact comparison, not the saved editor or authorization to submit. */
internal fun composeDraftBaselineHash(generation: Long, text: String, attachments: String,
                                      start: Int, end: Int, recipients: String?, query: String, mode: Int?): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fun number(value: Long) { digest.update(ByteBuffer.allocate(8).putLong(value).array()) }
    fun field(value: String?) {
        if (value == null) {
            number(-1)
        } else {
            val bytes = value.toByteArray(Charsets.UTF_8)
            number(bytes.size.toLong())
            digest.update(bytes)
        }
    }
    number(generation)
    field(text); field(attachments); number(start.toLong()); number(end.toLong())
    field(recipients); field(query); number(mode?.toLong() ?: -1L)
    return digest.digest().joinToString("") { "%02x".format(it) }
}
