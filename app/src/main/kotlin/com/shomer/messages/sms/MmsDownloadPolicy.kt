package com.shomer.messages.sms

internal object MmsDownloadPolicy {
    const val MAX_AUTO = 2
    const val TIMEOUT = 90_000L
    const val BACKOFF = 15_000L

    data class Source(val id: Long, val sim: Int, val location: String, val transaction: String, val date: Long) {
        fun carrierMatch(other: Source) = sim >= 0 && sim == other.sim && location.isNotBlank() &&
            location == other.location && transaction == other.transaction
    }
    data class State(val count: Int, val token: String?, val until: Long)
    enum class Decision { START, ACTIVE, SHOW_STUB }
    fun decision(s: State?, now: Long, automatic: Boolean): Decision = when {
        s?.token != null && s.until > now -> Decision.ACTIVE
        !automatic -> Decision.START
        (s?.count ?: 0) >= MAX_AUTO || s?.let { it.token == null && it.until > now } == true -> Decision.SHOW_STUB
        else -> Decision.START
    }
    fun claim(s: State?, now: Long, token: String, automatic: Boolean) =
        State((s?.count ?: 0) + if (automatic) 1 else 0, token, now + TIMEOUT)
    fun fail(s: State, now: Long) = State(s.count, null, now + BACKOFF)
}
