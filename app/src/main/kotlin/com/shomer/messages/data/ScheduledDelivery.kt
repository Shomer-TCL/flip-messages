package com.shomer.messages.data

internal object ScheduledDelivery {
    // Covers ordinary inexact-alarm delay; long outages must not change the meaning of "send at".
    private const val GRACE_MILLIS = 15 * 60 * 1000L

    enum class Decision { WAIT, SEND, HOLD }

    fun earliestAutomatic(now: Long): Long = now - GRACE_MILLIS

    fun decision(at: Long, now: Long): Decision = when {
        at > now -> Decision.WAIT
        at < earliestAutomatic(now) -> Decision.HOLD
        else -> Decision.SEND
    }
}
