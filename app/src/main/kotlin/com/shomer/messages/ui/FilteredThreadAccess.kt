package com.shomer.messages.ui

import android.os.SystemClock
import java.util.UUID

/** A password-unlocked list can open exactly one matching filtered thread;
 * a restored Intent or another compose/search route has no such authority. */
internal object FilteredThreadAccess {
    const val EXTRA = "filtered_thread_grant"
    private data class Grant(val id: Long, val issued: Long)
    private val grants = LinkedHashMap<String, Grant>()

    @Synchronized fun issue(id: Long): String {
        val now = SystemClock.elapsedRealtime()
        grants.entries.removeAll { now - it.value.issued !in 0..15_000L }
        while (grants.size >= 8) grants.remove(grants.keys.first())
        return UUID.randomUUID().toString().also { grants[it] = Grant(id, now) }
    }

    @Synchronized fun consume(id: Long, token: String?): Boolean {
        val grant = token?.let(grants::remove) ?: return false
        return grant.id == id && SystemClock.elapsedRealtime() - grant.issued in 0..15_000L
    }
}
