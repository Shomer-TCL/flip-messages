package com.shomer.messages.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SimBrowseNavigationTest {
    private val first = SimTarget(12, 0, 2)
    private val replacement = SimTarget(12, 0, 8)
    private val fixture = SimRecord(first, 3, "fixture", "test only", "1")

    @Test fun uncommittedChooserCanRequestFreshReadOfPriorPinOnly() {
        assertEquals(SimBrowseReturn(first, fixture), simBrowseReturn(first, fixture, false, true))
        assertNull(simBrowseReturn(null, fixture, false, true))
        assertNull(simBrowseReturn(first, fixture, true, true))
        assertNull(simBrowseReturn(first, fixture, false, false))
        assertEquals(SimBrowseReturn(first, null),
            simBrowseReturn(first, fixture.copy(target = replacement), false, true))
        assertFalse(SimReadPolicy.matches(first, listOf(replacement)))
    }

    @Test fun exactRecordCanMoveButReplacementAndAmbiguityCannotInheritItsFocus() {
        val other = fixture.copy(index = 2, body = "second fixture")
        assertEquals(1, simBrowseFocus(listOf(other, fixture), fixture))
        assertNull(simBrowseFocus(listOf(fixture.copy(target = replacement)), fixture))
        assertNull(simBrowseFocus(listOf(fixture.copy(body = "updated fixture")), fixture))
        assertNull(simBrowseFocus(listOf(fixture, fixture), fixture))
        assertNull(simBrowseFocus(listOf(fixture, fixture.copy(body = "ambiguous")), fixture))
    }

    @Test fun mediaTabUsesAnExactFreshPressAndClearsOnPickerTransition() {
        val tab = PanelSoftkeyPress()
        val press = KeypadPressIdentity(7, 3, 900L)
        assertFalse(tab.up(press, canceled = false, available = true))
        tab.down(press, repeatCount = 0, available = true)
        tab.clear()
        assertFalse(tab.up(press, canceled = false, available = true))
        tab.down(press, repeatCount = 0, available = true)
        assertFalse(tab.up(press.copy(device = 4), canceled = false, available = true))
        assertTrue(tab.up(press, canceled = false, available = true))
        assertFalse(tab.up(press, canceled = false, available = true))
    }
}
