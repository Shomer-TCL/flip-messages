package com.shomer.messages.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmojiPickerPolicyTest {
    private val physical = KeypadPressIdentity(23, 4, 100L)
    private val cell = EmojiPressTarget(page = 2, row = 3)

    @Test fun orphanOrNoSelectedRowCannotPickTheFirstCell() {
        val gate = EmojiPickerPress()
        assertFalse(gate.up(physical, false, cell))
        gate.down(physical, 0, null)
        assertFalse(gate.up(physical, false, cell))
    }

    @Test fun pageChangeOrRowChangeInvalidatesTheOriginalPress() {
        val gate = EmojiPickerPress()
        gate.down(physical, 0, cell)
        assertFalse(gate.up(physical, false, cell.copy(page = 3)))
        gate.down(physical, 0, cell)
        assertFalse(gate.up(physical, false, cell.copy(row = 0)))
        gate.down(physical, 0, cell)
        gate.clear()
        assertFalse(gate.up(physical, false, cell))
    }

    @Test fun exactMatchingReleaseCanSelectOnlyOnce() {
        val gate = EmojiPickerPress()
        gate.down(physical, 0, cell)
        gate.down(physical, 1, cell.copy(row = 9))
        assertFalse(gate.up(physical.copy(device = 5), false, cell))
        assertTrue(gate.up(physical, false, cell))
        assertFalse(gate.up(physical, false, cell))
        gate.down(physical, 0, cell)
        assertFalse(gate.up(physical, true, cell))
    }

    @Test fun reversedSelectionUsesSameReplacementRangeAsForwardSelection() {
        assertEquals(EmojiSelection(2, 5), emojiSelection(8, 5, 2))
        assertEquals(EmojiSelection(2, 5), emojiSelection(8, 2, 5))
        assertEquals(EmojiSelection(5, 5), emojiSelection(8, -1, 5))
        assertEquals(EmojiSelection(0, 0), emojiSelection(8, -1, -1))
    }

    @Test fun caretUsesActualTextAcceptedByTheInputFilter() {
        val selected = emojiSelection(8, 5, 2)
        assertEquals(4, selected.caretAfterReplacement(oldLength = 8, newLength = 7))
        assertEquals(2, selected.caretAfterReplacement(oldLength = 8, newLength = 5))
    }
}
