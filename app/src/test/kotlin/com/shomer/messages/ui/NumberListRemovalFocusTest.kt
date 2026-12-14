package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NumberListRemovalFocusTest {
    @Test fun removingFirstMiddleOrLastKeepsFocusWithinRemainingRows() {
        assertEquals(0, numberRemovalFocusIndex(0, 2))
        assertEquals(1, numberRemovalFocusIndex(1, 2))
        assertEquals(1, numberRemovalFocusIndex(2, 2))
    }

    @Test fun noLocalFocusTargetWhenLastRowWasRemovedOrIndexIsInvalid() {
        assertNull(numberRemovalFocusIndex(0, 0))
        assertNull(numberRemovalFocusIndex(-1, 2))
    }

    @Test fun onlyFocusedRemovalRestoresLocallyAndMissingTargetReturnsToInput() {
        val path = "src/main/kotlin/com/shomer/messages/ui/NumberListPicker.kt"
        val source = listOf(File(path), File("app/$path")).first { it.isFile }.readText()
        val rebuild = source.substringAfter("fun refreshChosen(").substringBefore("fun addNumber(")
        assertTrue(rebuild.contains("focusAfterRemoval: Int? = null"))
        assertTrue(rebuild.contains("val restore = removedIndex.takeIf { hasFocus() }"))
        assertTrue(rebuild.indexOf("val restore =") < rebuild.indexOf("chosen.removeAt(removedIndex)"))
        assertTrue(rebuild.contains("refreshChosen(restore)"))
        assertTrue(rebuild.contains("if (next?.let { removeTargets[it].requestFocus() } != true) input.requestFocus()"))
    }
}
