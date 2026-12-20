package com.shomer.messages.ui

import org.junit.Assert.*
import org.junit.Test

class VoicePressTest {
    private val key = VoicePress.Key(1, 23, 1_000)

    @Test fun matchingShortReleaseIsOneTap() {
        val press = VoicePress()
        press.arm(key)
        assertEquals(VoicePress.Release.TAP, press.release(key, 1_349, true))
        assertEquals(VoicePress.Release.CONSUME, press.release(key, 1_349, true))
        assertFalse(press.beginHold(key))
    }

    @Test fun lostTimerDoesNotTurnLongReleaseIntoSend() {
        val press = VoicePress()
        press.arm(key)
        assertEquals(VoicePress.Release.CONSUME, press.release(key, 1_350, true))
        assertFalse(press.active)
    }

    @Test fun heldGestureRequiresMatchingDeviceCodeAndDownTime() {
        val press = VoicePress()
        press.arm(key)
        assertTrue(press.beginHold(key))
        assertFalse(press.beginHold(key))
        assertEquals(VoicePress.Release.IGNORE, press.release(key.copy(deviceId = 2), 1_900, true))
        assertEquals(VoicePress.Release.IGNORE, press.release(key.copy(keyCode = 66), 1_900, true))
        assertEquals(VoicePress.Release.IGNORE, press.release(key.copy(downTime = 999), 1_900, true))
        assertTrue(press.active)
        assertEquals(VoicePress.Release.ATTACH, press.release(key, 1_900, true))
    }

    @Test fun interruptedHoldCannotAttachOrEndNewGesture() {
        val press = VoicePress()
        val fresh = key.copy(downTime = 2_000)
        press.arm(key)
        assertTrue(press.beginHold(key))
        press.cancel()
        assertFalse(press.beginHold(key))
        press.arm(fresh)
        assertEquals(VoicePress.Release.CONSUME, press.release(key, 2_100, true))
        assertTrue(press.matches(fresh))
        assertEquals(VoicePress.Release.TAP, press.release(fresh, 2_200, true))
    }

    @Test fun canceledOrOutOfOrderReleaseDoesNothing() {
        val press = VoicePress()
        press.arm(key)
        assertTrue(press.beginHold(key))
        assertEquals(VoicePress.Release.CONSUME, press.release(key, 2_000, false))
        val fresh = key.copy(downTime = 3_000)
        press.arm(fresh)
        assertEquals(VoicePress.Release.CONSUME, press.release(fresh, 2_999, true))
    }

    @Test fun carrierBudgetLeavesRoomForContentsAndNeverGoesNegative() {
        assertEquals(100L * 1024, VoiceRecordingBudget.remaining(200L * 1024, 40L * 1024, 10L * 1024))
        assertEquals(0L, VoiceRecordingBudget.remaining(24L * 1024, 0, 0))
        assertEquals(0L, VoiceRecordingBudget.remaining(100L * 1024, Long.MAX_VALUE, 0))
        assertEquals(0L, VoiceRecordingBudget.remaining(100L * 1024, 0, Long.MAX_VALUE))
    }
}
