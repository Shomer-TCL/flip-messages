package com.shomer.messages.sms

internal object MmsDownloadPolicy {
    const val MAX_AUTO = 2
    const val MAX_ACTIVE = 2

    /** Active reservations only; no carrier work on unknown lines. */
    fun hasCapacity(sim: Int, activeLines: Collection<Int>): Boolean =
        sim >= 0 && sim !in activeLines && activeLines.size < MAX_ACTIVE
    const val TIMEOUT = 90_000L
    const val BACKOFF = 15_000L

    data class Source(val id: Long, val sim: Int, val location: String, val transaction: String, val date: Long) {
        fun carrierMatch(other: Source) = sim >= 0 && sim == other.sim && location.isNotBlank() &&
            location == other.location && transaction == other.transaction
    }
    data class State(val count: Int, val token: String?, val until: Long, val manual: Boolean = false)
    enum class Decision { START, ACTIVE, SHOW_STUB }
    fun decision(s: State?, now: Long, automatic: Boolean): Decision = when {
        s?.token != null && s.until > now -> Decision.ACTIVE
        !automatic -> Decision.START
        (s?.count ?: 0) >= MAX_AUTO || s?.let { it.token == null && (it.until - now) in 1..BACKOFF } == true -> Decision.SHOW_STUB
        else -> Decision.START
    }
    /** Persisted lease/backoff timer remaining after process death. Never wait forever after a clock correction. */
    fun recoveryWait(s: State?, now: Long, automatic: Boolean): Long? {
        if (s == null) return null
        if (s.token != null) return (s.until - now).coerceIn(0, TIMEOUT)
        if (!automatic || s.count >= MAX_AUTO) return null
        return (s.until - now).coerceIn(0, BACKOFF)
    }

    fun claim(s: State?, now: Long, token: String, automatic: Boolean) =
        State((s?.count ?: 0) + if (automatic) 1 else 0, token, now + TIMEOUT, manual = !automatic)
    fun matchesManualResult(state: State?, token: String): Boolean =
        state != null && state.token == token && state.manual

    fun fail(s: State, now: Long) = State(s.count, null, now + BACKOFF, manual = s.manual)
}
