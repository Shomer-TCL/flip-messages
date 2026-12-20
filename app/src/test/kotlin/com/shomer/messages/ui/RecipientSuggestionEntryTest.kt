package com.shomer.messages.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipientSuggestionEntryTest {
    @Test fun sameQueryRefreshPreservesTheSingleExplicitEntry() {
        val entry = RecipientSuggestionEntry()
        entry.request("Sarah", false)
        entry.retainFor("Sarah", false)
        assertTrue(entry.consume("Sarah", false))
        assertFalse(entry.consume("Sarah", false))
    }

    @Test fun replacementQueryCannotInheritOldEntryEvenIfUserTypesBack() {
        val entry = RecipientSuggestionEntry()
        entry.request("Sarah", false)
        entry.retainFor("Sara", false)
        entry.retainFor("Sarah", false)
        assertFalse(entry.consume("Sarah", false))
    }

    @Test fun pickerChangeOrNavigationCancelsDeferredEntry() {
        val entry = RecipientSuggestionEntry()
        entry.request("Sarah", false)
        entry.retainFor("Sarah", true)
        assertFalse(entry.consume("Sarah", true))
        entry.request("Sarah", true)
        entry.clear()
        assertFalse(entry.consume("Sarah", true))
    }
}
