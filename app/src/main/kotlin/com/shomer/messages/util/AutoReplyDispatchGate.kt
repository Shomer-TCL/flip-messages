package com.shomer.messages.util

import java.security.MessageDigest

/** A crash between arm and queue acceptance must never authorize an automatic replay. */
internal object AutoReplyDispatchGate {
    private val tokenFormat = Regex("[0-9a-f]{64}")

    data class Fence(val token: String, val armedAt: Long) {
        fun encode(): String = "$token:$armedAt"
    }

    fun decode(encoded: String?): Fence? {
        val fields = encoded?.split(':', limit = 2) ?: return null
        if (fields.size != 2 || !tokenFormat.matches(fields[0])) return null
        return fields[1].toLongOrNull()?.takeIf { it > 0 }?.let { Fence(fields[0], it) }
    }

    fun token(vararg fields: Any?): String {
        val data = MessageDigest.getInstance("SHA-256")
        for (f in fields) {
            val bytes = f?.toString().orEmpty().toByteArray(Charsets.UTF_8)
            data.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
            data.update(bytes)
        }
        return data.digest().joinToString("") { "%02x".format(it) }
    }

    fun permitted(old: Fence?, token: String, now: Long, cooldown: Long): Boolean {
        if (old == null) return true
        if (old.token == token) return false
        // A backward wall-clock correction must not defeat the shared
        // anti-loop floor. Resume after the clock reaches the fenced window.
        return old.armedAt <= now && now - old.armedAt >= cooldown
    }

    fun withinCooldown(previous: Long, now: Long, cooldown: Long): Boolean =
        previous > 0 && (previous > now || now - previous < cooldown)
}
