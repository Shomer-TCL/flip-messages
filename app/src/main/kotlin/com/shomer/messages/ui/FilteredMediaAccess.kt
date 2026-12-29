package com.shomer.messages.ui

import android.os.SystemClock
import java.util.UUID

/** One child-viewer grant from the exact password-unlocked Thread route.
 * No authorization in saved state, public extras, or disk. */
internal class FilteredMediaGrants(private val now: () -> Long) {
    private data class Grant(val conversation: Long, val owner: String, val issued: Long)
    private val grants = LinkedHashMap<String, Grant>()
    @Synchronized fun issue(conversation: Long, owner: String): String {
        val time = now()
        grants.entries.removeAll { time - it.value.issued !in 0..15_000L }
        while (grants.size >= 8) grants.remove(grants.keys.first())
        return UUID.randomUUID().toString().also { grants[it] = Grant(conversation, owner, time) }
    }
    @Synchronized fun consume(conversation: Long, owner: String?, token: String?): Boolean {
        val grant = token?.let(grants::remove) ?: return false
        return grant.conversation == conversation && grant.owner == owner &&
            now() - grant.issued in 0..15_000L
    }
}
internal object FilteredMediaAccess {
    private val grants = FilteredMediaGrants(SystemClock::elapsedRealtime)
    fun issue(conversation: Long, owner: String) = grants.issue(conversation, owner)
    fun consume(conversation: Long, owner: String?, token: String?) = grants.consume(conversation, owner, token)
}
