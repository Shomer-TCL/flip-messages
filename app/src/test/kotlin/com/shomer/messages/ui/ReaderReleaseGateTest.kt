package com.shomer.messages.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderReleaseGateTest {
    private val page = KeypadPressIdentity(22, 1, 100)
    private val other = KeypadPressIdentity(66, 1, 105)

    @Test fun matchingReleaseFiresOnceDespiteHeldRepeats() {
        val gate = ReaderReleaseGate()
        assertFalse(gate.up(page, canceled = false, focused = true))
        gate.down(page, repeatCount = 0)
        gate.down(page, repeatCount = 4)
        assertTrue(gate.up(page, canceled = false, focused = true))
        assertFalse(gate.up(page, canceled = false, focused = true))
    }

    @Test fun canceledOrUnfocusedReleaseConsumesWithoutAction() {
        val gate = ReaderReleaseGate()
        gate.down(page, repeatCount = 0)
        assertFalse(gate.up(page, canceled = true, focused = true))
        assertFalse(gate.up(page, canceled = false, focused = true))
        gate.down(page, repeatCount = 0)
        assertFalse(gate.up(page, canceled = false, focused = false))
        assertFalse(gate.up(page, canceled = false, focused = true))
    }

    @Test fun focusLossOrOtherReaderGestureDisarmsExistingPress() {
        val gate = ReaderReleaseGate()
        gate.down(page, repeatCount = 0, focused = false)
        assertFalse(gate.up(page, canceled = false, focused = true))
        gate.down(page, repeatCount = 0, focused = true)
        gate.clear()
        assertFalse(gate.up(page, canceled = false, focused = true))
        gate.down(page, repeatCount = 0, focused = true)
        assertTrue(gate.up(page, canceled = false, focused = true))
    }

    @Test fun strayDeviceOrEarlierKeyCannotStealTheNewPress() {
        val gate = ReaderReleaseGate()
        gate.down(page, repeatCount = 0)
        gate.down(other, repeatCount = 0)
        assertFalse(gate.up(page, canceled = false, focused = true))
        assertFalse(gate.up(other.copy(device = 2), canceled = false, focused = true))
        assertTrue(gate.up(other, canceled = false, focused = true))
    }
}
