package com.shomer.messages.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleStepperDirectionTest {
    @Test fun ltrPhysicalKeysMatchTheVisibleArrows() {
        assertFalse(scheduleStepperIncreases(physicalRight = false, rtl = false))
        assertTrue(scheduleStepperIncreases(physicalRight = true, rtl = false))
    }

    @Test fun rtlPhysicalKeysMatchTheMirroredArrows() {
        assertTrue(scheduleStepperIncreases(physicalRight = false, rtl = true))
        assertFalse(scheduleStepperIncreases(physicalRight = true, rtl = true))
    }
}
