package com.shomer.messages.ui

import org.junit.Assert.*
import org.junit.Test

class KeypadSafetyTest {
    @Test fun aFreshMatchingReleaseIsRequired() {
        val down = KeypadPressIdentity(23, 6, 1000)
        assertTrue(down.acceptsRelease(23, 6, 1000, false))
        assertFalse(down.acceptsRelease(23, 6, 1000, true))
        assertFalse(down.acceptsRelease(23, 6, 999, false))
        assertFalse(down.acceptsRelease(23, 5, 1000, false))
        assertFalse(down.acceptsRelease(4, 6, 1000, false))
    }
}
