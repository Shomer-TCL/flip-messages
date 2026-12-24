package com.shomer.messages.ui

import org.junit.Assert.*
import org.junit.Test

class ReplayedPressesTest {
    @Test fun onlyTheAppsOwnPressIsRecognised() {
        val presses = ReplayedPresses()
        presses.add(100)
        assertTrue(presses.owns(-1, 100))
        assertFalse("a real key at the same moment", presses.owns(3, 100))
        assertFalse("another press", presses.owns(-1, 101))
    }

    @Test fun aPressThatNeverCameBackIsNoticed() {
        val presses = ReplayedPresses()
        presses.add(100)
        presses.add(200)
        assertFalse(presses.wasReached(100))
        presses.reached(100)
        assertTrue(presses.wasReached(100))
        assertFalse(presses.wasReached(200))
    }

    @Test fun oldPressesAreForgotten() {
        val presses = ReplayedPresses()
        for (time in 1L..20L) presses.add(time)
        assertFalse(presses.owns(-1, 1))
        assertTrue(presses.owns(-1, 20))
    }
}
