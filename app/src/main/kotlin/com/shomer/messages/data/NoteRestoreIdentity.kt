package com.shomer.messages.data

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** Conservative, ordered identity for private notes, never used for SMS/MMS routing. */
internal object NoteRestoreIdentity {
    const val MAX_PART_BYTES = 32L * 1024 * 1024
    const val MAX_LOCAL_SCAN_BYTES = 512L * 1024 * 1024

    data class PartHeader(val name: String, val mime: String)
    data class Header(
        val date: Long, val text: String, val deletedAt: Long?, val parts: List<PartHeader>
    )
    data class Fingerprint(val bytes: Long, val sha256: String)
    data class Identity(val header: Header, val parts: List<Fingerprint>) {
        init { require(header.parts.size == parts.size) }
    }

    /** A pre-existing note can satisfy only one occurrence in the archive. */
    class Stock {
        private val copies = HashMap<Identity, Int>()

        fun add(identity: Identity) {
            copies[identity] = (copies[identity] ?: 0) + 1
        }

        fun take(identity: Identity): Boolean {
            val available = copies[identity] ?: return false
            if (available == 1) copies.remove(identity) else copies[identity] = available - 1
            return true
        }
    }

    /** Read exactly the advertised bytes + one EOF check, optionally copying the same verified stream. */
    fun digest(
        input: InputStream, bytes: Long, output: OutputStream? = null,
        checkActive: () -> Unit = {}
    ): Fingerprint? {
        if (bytes !in 1L..MAX_PART_BYTES) return null
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var remaining = bytes
        while (remaining > 0) {
            checkActive()
            val n = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (n <= 0) return null
            digest.update(buffer, 0, n)
            output?.write(buffer, 0, n)
            remaining -= n
        }
        checkActive()
        if (input.read() != -1) return null
        val hex = digest.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        return Fingerprint(bytes, hex)
    }
}
