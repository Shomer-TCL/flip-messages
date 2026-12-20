package com.shomer.messages.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaBarsPressTest {
    private val left = KeypadPressIdentity(1, 1, 1_000)
    private val menu = KeypadPressIdentity(2, 1, 1_010)

    @Test fun revealAndMenuEchoOwnSeparateEdges() {
        val bars = MediaBarsPress()
        assertTrue(bars.down(left, 1_000, false, true, true, false))
        assertTrue(bars.down(menu, 1_010, false, false, true, true))
        assertTrue(bars.down(left, 1_020, true, false, true, false))
        assertTrue(bars.down(menu, 1_021, true, false, true, true))
        assertTrue(bars.up(left))
        assertTrue(bars.up(menu))
        assertFalse(bars.down(left.copy(downTime = 1_040), 1_040, false, false, true, false))
    }

    @Test fun staleEdgesAndWindowLossDoNotOwnAFreshPress() {
        val bars = MediaBarsPress()
        assertTrue(bars.down(left, 1_000, false, true, true, false))
        assertFalse(bars.up(left.copy(device = 8)))
        assertFalse(bars.down(left.copy(downTime = 1_040), 1_040, true, false, true, false))
        assertTrue(bars.up(left))
        bars.cancel()
        assertFalse(bars.down(menu, 1_100, false, false, true, true))
        assertFalse(bars.up(menu))
    }

    @Test fun hiddenMenuRepeatCannotExtendEchoWindow() {
        val bars = MediaBarsPress()
        assertTrue(bars.down(menu, 1_010, false, true, true, true))
        assertTrue(bars.down(menu, 1_399, true, false, true, true))
        assertTrue(bars.up(menu))
        assertFalse(bars.down(menu.copy(downTime = 1_410), 1_410, false, false, true, true))
    }
}
