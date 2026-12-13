package com.shomer.messages.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoReplyWindowTest {
    @Test fun mondayWindowStartsMondayAndContinuesEarlyTuesday() {
        val monday = setOf(1)
        assertFalse(AutoReplyWindow.isActive(1320, 360, monday, 1, 300))
        assertTrue(AutoReplyWindow.isActive(1320, 360, monday, 1, 1320))
        assertTrue(AutoReplyWindow.isActive(1320, 360, monday, 2, 360))
        assertFalse(AutoReplyWindow.isActive(1320, 360, monday, 2, 361))
    }

    @Test fun earlySundayUsesSaturdayAndOrdinaryWindowsUseToday() {
        assertTrue(AutoReplyWindow.isActive(1380, 60, setOf(6), 0, 0))
        assertFalse(AutoReplyWindow.isActive(1380, 60, setOf(0), 0, 0))
        assertTrue(AutoReplyWindow.isActive(360, 420, setOf(0), 0, 420))
        assertFalse(AutoReplyWindow.isActive(360, 420, setOf(6), 0, 420))
        assertTrue(AutoReplyWindow.isActive(1380, 60, null, 0, 1))
    }
}
