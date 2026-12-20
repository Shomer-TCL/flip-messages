package com.shomer.messages.data

internal object ScheduledDelivery {
    // Covers ordinary inexact-alarm delay; long outages must not change the meaning of "send at".
    private const val GRACE_MILLIS = 15 * 60 * 1000L

    enum class Decision { WAIT, SEND, HOLD }

    /** Alarm/provider failures are local to one message. Cancellation still ends the sweep. */
    suspend fun <T> eachIsolated(entries: Iterable<T>, onFailure: (T, Exception) -> Unit,
                                 handle: suspend (T) -> Unit) {
        for (entry in entries) {
            try { handle(entry) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { onFailure(entry, e) }
        }
    }

    fun earliestAutomatic(now: Long): Long = now - GRACE_MILLIS

    fun decision(at: Long, now: Long): Decision = when {
        at > now -> Decision.WAIT
        at < earliestAutomatic(now) -> Decision.HOLD
        else -> Decision.SEND
    }
}
