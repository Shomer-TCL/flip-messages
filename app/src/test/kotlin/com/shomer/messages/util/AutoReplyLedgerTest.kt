package com.shomer.messages.util

import org.junit.Assert.*
import org.junit.Test

class AutoReplyLedgerTest {
    private val token = AutoReplyDispatchGate.token("incoming-a")
    private val other = AutoReplyDispatchGate.token("incoming-b")
    private val now = 2_000_000L
    private val floor = AutoReply.LOOP_WINDOW_MS
    private fun ok(current: List<AutoReplyLedger.Entry> = emptyList(),
                   others: List<AutoReplyLedger.Entry> = emptyList(),
                   once: Boolean = true, interval: Long = floor) =
        AutoReplyLedger.permits(current, others, token, now, once, interval)

    @Test fun quotaBelongsOnlyToTheSelectedChannelButRecentReplyBlocksBoth() {
        assertFalse(ok(current = listOf(AutoReplyLedger.Entry(once = true))))
        assertTrue(ok(others = listOf(AutoReplyLedger.Entry(once = true))))
        assertFalse(ok(others = listOf(AutoReplyLedger.Entry(last = now - floor + 1))))
        assertTrue(ok(others = listOf(AutoReplyLedger.Entry(last = now - floor))))
        assertFalse(ok(current = listOf(AutoReplyLedger.Entry(last = now - floor)),
            once = false, interval = 600_000L))
        assertTrue(ok(others = listOf(AutoReplyLedger.Entry(last = now - floor)),
            once = false, interval = 600_000L))
    }

    @Test fun wallClockRollbackDoesNotOpenEitherChannelOrUncertainAttempt() {
        assertFalse(ok(current = listOf(AutoReplyLedger.Entry(last = now + 60_000))))
        assertFalse(ok(others = listOf(AutoReplyLedger.Entry(last = now + 60_000))))
        assertFalse(ok(others = listOf(AutoReplyLedger.Entry(pending =
            AutoReplyDispatchGate.Fence(other, now + 60_000)))))
    }

    @Test fun replayOrCrashFenceCannotChangeChannelsToBypassAReply() {
        val old = AutoReplyLedger.Entry(source = token)
        assertFalse(ok(current = listOf(old)))
        assertFalse(ok(others = listOf(old)))
        val armed = AutoReplyLedger.Entry(pending =
            AutoReplyDispatchGate.Fence(token, now - floor * 2))
        assertFalse(ok(current = listOf(armed)))
        assertFalse(ok(others = listOf(armed)))
        val recentOther = AutoReplyLedger.Entry(pending =
            AutoReplyDispatchGate.Fence(other, now - 5))
        assertFalse(ok(others = listOf(recentOther)))
        val agedOther = AutoReplyLedger.Entry(pending =
            AutoReplyDispatchGate.Fence(other, now - floor))
        assertTrue(ok(others = listOf(agedOther)))
        assertFalse(ok(current = listOf(agedOther), once = false, interval = 600_000L))
    }
}
