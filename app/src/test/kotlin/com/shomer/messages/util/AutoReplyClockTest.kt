package com.shomer.messages.util

import org.junit.Assert.*
import org.junit.Test

class AutoReplyClockTest {
    private val floor = 300_000L
    private val token = AutoReplyDispatchGate.token("source")
    private val other = AutoReplyDispatchGate.token("other")
    private val first = AutoReplyClock.Sample(10_000_000, 1_000_000, "b7")
    private fun cooling(now: AutoReplyClock.Sample, wall: Long, stamp: AutoReplyClock.Stamp?, window: Long = floor) =
        AutoReplyClock.cooling(now, wall, stamp, window, floor)

    @Test fun newReceiptUsesSameBootElapsedDespiteForwardOrBackwardWallJump() {
        val stamp = AutoReplyClock.stamp(first, source = token)
        assertEquals(stamp, AutoReplyClock.decode(stamp.encode()))
        val forward = first.copy(wall = first.wall + 365L * 86_400_000, elapsed = first.elapsed + floor - 1)
        assertTrue(cooling(forward, first.wall, stamp))
        val backward = first.copy(wall = first.wall - 1_000_000, elapsed = first.elapsed + floor)
        assertFalse(cooling(backward, first.wall, stamp))
    }

    @Test fun legacyFarFutureReceiptRebasesOnceThenExpiresWithoutChangingSourceOrWall() {
        val future = 1_000_000_000_000L
        val initial = AutoReplyClock.resolve(first, future, token, null)
        assertTrue(initial.persist)
        val stamp = checkNotNull(initial.stamp)
        assertEquals(future, stamp.wall)
        assertEquals(token, stamp.source)
        val later = first.copy(elapsed = first.elapsed + floor - 1)
        val restored = AutoReplyClock.resolve(later, future, token, stamp.encode())
        assertFalse(restored.persist)
        assertTrue(cooling(later, future, restored.stamp))
        val expired = first.copy(elapsed = first.elapsed + floor)
        assertFalse(cooling(expired, future, AutoReplyClock.resolve(expired, future, token, stamp.encode()).stamp))
        // Source identity stays distinct even after expiry; a new record must
        // never use a previous token's clock anchor.
        assertTrue(AutoReplyClock.resolve(expired, future, other, stamp.encode()).persist)
        val entry = AutoReplyLedger.Entry(source = token, last = future, lastClock = stamp)
        assertFalse(AutoReplyLedger.permits(emptyList(), listOf(entry), token, expired.wall, false, floor, expired))
        assertTrue(AutoReplyLedger.permits(emptyList(), listOf(entry), other, expired.wall, false, floor, expired))
    }

    @Test fun newBootCannotUsePriorMonotonicClockOrStartWithImmediateReply() {
        val stamp = AutoReplyClock.stamp(first, source = token)
        val reboot = AutoReplyClock.Sample(first.wall + 86_400_000, 1_000, "b8")
        assertNull(AutoReplyClock.resolve(reboot, first.wall, token, stamp.encode()).stamp)
        assertTrue(cooling(reboot, first.wall, stamp))
        val later = reboot.copy(elapsed = floor, safeElapsed = floor)
        assertFalse(cooling(later, first.wall, stamp))
        val wrongClock = reboot.copy(wall = 1_000)
        val rebased = AutoReplyClock.resolve(wrongClock, first.wall, token, stamp.encode())
        assertTrue(rebased.persist)
        assertEquals("b8", rebased.stamp?.boot)
        assertTrue(cooling(wrongClock, first.wall, rebased.stamp))
    }

    @Test fun unknownBootIdentityRequiresSafeProcessFloorOnFallback() {
        val fallback = AutoReplyClock.Sample(first.wall + 86_400_000, 10_000_000,
            "p00000000-0000-0000-0000-000000000000", safeElapsed = 100)
        assertTrue(cooling(fallback, first.wall, null))
        assertFalse(cooling(fallback.copy(safeElapsed = floor), first.wall, null))
    }
}
