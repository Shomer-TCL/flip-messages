package com.shomer.messages.data

/** Bound time from the live callback, including deep sleep and queue contention. */
internal object AutoReplyFreshness {
    const val MAX_CONFIGURED_DELAY_MS = 120_000L
    private const val ADMISSION_GRACE_MS = 30_000L

    fun canAccept(startedAt: Long, now: Long, configuredDelayMs: Long): Boolean =
        startedAt >= 0 && now >= startedAt &&
            now - startedAt <= configuredDelayMs.coerceIn(0, MAX_CONFIGURED_DELAY_MS) + ADMISSION_GRACE_MS
}
