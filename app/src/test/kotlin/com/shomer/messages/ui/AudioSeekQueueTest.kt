package com.shomer.messages.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioSeekQueueTest {
    @Test fun fastTapsAccumulateWhileNativeReadoutHasNotMoved() {
        val seek = AudioSeekQueue()
        assertEquals(15_000, seek.shift(5_000, 10_000, 60_000))
        assertNull(seek.shift(5_000, 10_000, 60_000))
        assertNull(seek.shift(5_000, 10_200, 60_000))
        assertEquals(25_000, seek.settled(60_000))
        assertNull(seek.settled(60_000))
    }

    @Test fun oppositeTapsAtTheBoundaryDoNotGetStuckBehindClampedOvershoot() {
        val seek = AudioSeekQueue()
        assertEquals(60_000, seek.shift(5_000, 58_000, 60_000))
        assertNull(seek.shift(5_000, 58_000, 60_000))
        assertNull(seek.shift(-5_000, 58_000, 60_000))
        assertEquals(55_000, seek.settled(60_000))
        assertNull(seek.settled(60_000))
    }

    @Test fun preparingAndRoutingPreservePendingTargetInsteadOfStalePosition() {
        val old = AudioSeekQueue(6_000)
        assertNull(old.shift(5_000))
        assertEquals(11_000, old.prepared(60_000))
        assertNull(old.shift(5_000, 1_000, 60_000))
        val freshRoute = AudioSeekQueue(old.carry(1_000))
        assertEquals(16_000, freshRoute.prepared(60_000))
        assertNull(freshRoute.settled(60_000))
        assertEquals(19_000, freshRoute.carry(19_000))
    }

    @Test fun rewindSupersedesQueuedDeltasButDoesNotIssueASecondNativeSeek() {
        val seek = AudioSeekQueue()
        assertEquals(50_000, seek.shift(5_000, 45_000, 60_000))
        assertNull(seek.shift(5_000, 45_000, 60_000))
        assertNull(seek.rewind(60_000))
        assertEquals(0, seek.settled(60_000))
        assertNull(seek.settled(60_000))
    }
}
