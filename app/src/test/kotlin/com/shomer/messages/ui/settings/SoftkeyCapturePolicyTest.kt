package com.shomer.messages.ui.settings

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SoftkeyCapturePolicyTest {
    private val blocked = setOf(KeyEvent.KEYCODE_1)
    private val raw = KeyEvent.KEYCODE_SOFT_LEFT

    @Test fun onlyFreshUncanceledCaptureUpdatesTheWizard() {
        fun route(repeats: Int, canceled: Boolean) =
            SoftkeyCapturePolicy.physicalDown(raw, repeats, canceled, blocked)
        assertEquals(SoftkeyCapturePolicy.Result.CAPTURE, route(0, false))
        assertEquals(SoftkeyCapturePolicy.Result.IGNORE, route(1, false))
        assertEquals(SoftkeyCapturePolicy.Result.IGNORE, route(0, true))
        assertTrue(SoftkeyCapturePolicy.canCapture(KeyEvent.KEYCODE_SOFT_RIGHT, blocked))
    }

    @Test fun keypadEnterIsNavigationForPhysicalAndReservedForManual() {
        for (k in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            assertEquals(SoftkeyCapturePolicy.Result.NAVIGATION, SoftkeyCapturePolicy.physicalDown(k, 0, false, blocked))
            assertFalse(SoftkeyCapturePolicy.canCapture(k, blocked))
        }
        assertEquals(SoftkeyCapturePolicy.Result.NAVIGATION,
            SoftkeyCapturePolicy.physicalDown(KeyEvent.KEYCODE_DPAD_UP, 2, false, blocked))
    }

    @Test fun backAndOrdinaryReservedKeysKeepTheirRoles() {
        assertEquals(SoftkeyCapturePolicy.Result.BACK,
            SoftkeyCapturePolicy.physicalDown(KeyEvent.KEYCODE_BACK, 0, false, blocked))
        assertEquals(SoftkeyCapturePolicy.Result.REJECT,
            SoftkeyCapturePolicy.physicalDown(KeyEvent.KEYCODE_1, 0, false, blocked))
        assertFalse(SoftkeyCapturePolicy.canCapture(KeyEvent.KEYCODE_1, blocked))
    }
}
