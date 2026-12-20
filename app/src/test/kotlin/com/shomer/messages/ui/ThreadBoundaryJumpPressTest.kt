package com.shomer.messages.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreadBoundaryJumpPressTest {
    private val jump = ThreadBoundaryJumpPress()
    private val key = KeypadPressIdentity(8, 4, 1000)

    @Test fun releaseFromComposerCannotJumpAfterFocusMovesToHistory() {
        assertFalse(jump.up(key, 9L, canceled = false))
    }

    @Test fun historyPressRunsOnlyOnce() {
        jump.down(key, 9L)
        assertTrue(jump.up(key, 9L, canceled = false))
        assertFalse(jump.up(key, 9L, canceled = false))
    }

    @Test fun changedViewportOrWindowCannotReplay() {
        jump.down(key, 9L)
        assertFalse(jump.up(key, 10L, canceled = false))
        assertFalse(jump.up(key, 9L, canceled = false))
        jump.down(key, 10L)
        jump.cancel()
        assertFalse(jump.up(key, 10L, canceled = false))
    }

    @Test fun canceledAndDifferentPhysicalReleasesCannotJump() {
        jump.down(key, 9L)
        assertFalse(jump.up(key, 9L, canceled = true))
        assertFalse(jump.up(key, 9L, canceled = false))
        for (other in listOf(key.copy(code = 14), key.copy(device = 5), key.copy(downTime = 1100))) {
            jump.down(key, 9L)
            assertFalse(jump.up(other, 9L, canceled = false))
            assertTrue(jump.up(key, 9L, canceled = false))
        }
    }

    @Test fun oldTopReleaseCannotStealNewBottomPress() {
        val bottom = key.copy(code = 14, downTime = 1050)
        jump.down(key, 9L)
        jump.cancel()
        jump.down(bottom, 10L)
        assertFalse(jump.up(key, 10L, canceled = false))
        assertTrue(jump.up(bottom, 10L, canceled = false))
        assertFalse(jump.up(bottom, 10L, canceled = false))
    }
}
