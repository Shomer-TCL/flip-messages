package com.shomer.messages.ui.settings

import com.shomer.messages.ui.KeypadPressIdentity
import com.shomer.messages.ui.PanelSoftkeyPress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BoundSettingsRowTest {
    private val first = BoundSettingsRow(1L, "Fixture", "same label")
    private val second = BoundSettingsRow(2L, "Fixture", "same label")

    @Test fun reorderingOrShrinkingDoesNotRetargetThePaintedRow() {
        assertNull(currentBoundSettingsRow(listOf(second, first), 0, first))
        assertNull(currentBoundSettingsRow(emptyList(), 0, first))
        assertNull(currentBoundSettingsRow(listOf(first), -1, first))
        assertEquals(first, currentBoundSettingsRow(listOf(second, first), 1, first))
    }

    @Test fun actualRowSnapshotMustStillMatchEvenWhenItsIdIsUnchanged() {
        assertNull(currentBoundSettingsRow(listOf(first.copy(subtitle = "changed")), 0, first))
        assertEquals(first, currentBoundSettingsRow(listOf(first.copy()), 0, first))
    }

    @Test fun recyclingOrFocusLossDisarmsTheOldPhysicalSelect() {
        val key = KeypadPressIdentity(23, 1, 100L)
        val press = PanelSoftkeyPress()
        press.down(key, repeatCount = 0, available = true)
        press.clear()
        assertFalse(press.up(key, canceled = false, available = true))
        val fresh = key.copy(downTime = 200L)
        press.down(fresh, repeatCount = 0, available = true)
        assertFalse(press.up(key, canceled = false, available = true))
        assertTrue(press.up(fresh, canceled = false, available = true))
    }
}
