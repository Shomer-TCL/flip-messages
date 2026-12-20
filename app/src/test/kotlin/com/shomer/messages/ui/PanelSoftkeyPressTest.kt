package com.shomer.messages.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelSoftkeyPressTest {
    private val left = KeypadPressIdentity(1, 3, 100L)
    private val right = KeypadPressIdentity(2, 3, 200L)

    @Test fun orphanRepeatAndDuplicateUpDoNotConfirmChooser() {
        val press = PanelSoftkeyPress()
        assertFalse(press.up(right, canceled = false, available = true))
        press.down(right, 2, available = true)
        assertFalse(press.up(right, canceled = false, available = true))
        press.down(right, 0, available = true)
        press.down(right, 2, available = true)
        assertTrue(press.up(right, canceled = false, available = true))
        assertFalse(press.up(right, canceled = false, available = true))
    }

    @Test fun actionAppearingOrChangingUnderAHeldKeyDoesNotConfirm() {
        val press = PanelSoftkeyPress()
        press.down(right, 0, available = false)
        assertFalse(press.up(right, canceled = false, available = true))
        press.down(right, 0, available = true)
        press.clear()
        assertFalse(press.up(right, canceled = false, available = true))
    }

    @Test fun otherDeviceOrOldPressCannotConsumeLivePress() {
        val press = PanelSoftkeyPress()
        press.down(left, 0, available = true)
        press.down(right, 0, available = true)
        assertFalse(press.up(left, canceled = false, available = true))
        assertFalse(press.up(right.copy(device = 12), canceled = false, available = true))
        assertTrue(press.up(right, canceled = false, available = true))
    }

    @Test fun canceledOrUnfocusedReleaseNeverConfirms() {
        val press = PanelSoftkeyPress()
        press.down(right, 0, available = true)
        assertFalse(press.up(right, canceled = true, available = true))
        press.down(right, 0, available = true)
        assertFalse(press.up(right, canceled = false, available = false))
        press.down(right, 0, available = true)
        press.clear()
        assertFalse(press.up(right, canceled = false, available = true))
    }
}
