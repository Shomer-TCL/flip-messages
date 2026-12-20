package com.shomer.messages.ui

import org.junit.Assert.*
import org.junit.Test

class UiRequestGateTest {
    @Test fun onlyLatestRequestMayCompleteAndClearInvalidatesIt() {
        val gate = UiRequestGate()
        val first = gate.next()
        val second = gate.next()
        assertFalse(gate.isCurrent(first))
        assertTrue(gate.isCurrent(second))
        gate.invalidate()
        assertFalse(gate.isCurrent(second))
    }

    @Test fun normalSearchOmitsHiddenAndDisabledNotesButPreservesVisibleResults() {
        assertFalse(SearchScope.includes(hidden = true, notes = false, notesEnabled = true))
        assertFalse(SearchScope.includes(hidden = false, notes = true, notesEnabled = false))
        assertTrue(SearchScope.includes(hidden = false, notes = true, notesEnabled = true))
        assertTrue(SearchScope.includes(hidden = false, notes = false, notesEnabled = false))
        data class Hit(val convo: Long, val id: Long)
        val title = Hit(1, 50)
        val body = Hit(1, 51)
        val hidden = Hit(2, 52)
        val notes = Hit(3, 53)
        assertEquals(listOf(title, body), SearchScope.visibleHits(
            listOf(title, hidden, notes, title, body), setOf(1), Hit::convo, Hit::id
        ))
    }

    @Test fun punctuationDoesNotBecomeFtsSyntaxWhileNamesAndPrefixesSurvive() {
        assertEquals("\"jean*\" \"luc*\" \"שול*\" \"123*\"", SearchScope.prefixQuery("jean-luc שול(123)*"))
        assertEquals("", SearchScope.prefixQuery("..."))
    }

    @Test fun deferredFocusFollowsSameRowAcrossInsertionAndStopsIfRemoved() {
        val before = listOf(12L, 33L, 45L)
        assertEquals(1, stableRowPosition(33, 1, before.size, before::get))
        val inserted = listOf(99L) + before
        assertEquals(2, stableRowPosition(33, 1, inserted.size, inserted::get))
        val removed = inserted.filterNot { it == 33L }
        assertEquals(-1, stableRowPosition(33, 2, removed.size, removed::get))
    }

    @org.junit.Test fun hiddenSearchIsSeparateFromNormalSearch() {
        org.junit.Assert.assertTrue(SearchScope.includes(true, false, true, hiddenOnly = true))
        org.junit.Assert.assertFalse(SearchScope.includes(false, false, true, hiddenOnly = true))
        org.junit.Assert.assertFalse(SearchScope.includes(true, true, false, hiddenOnly = true))
        org.junit.Assert.assertFalse(SearchScope.includes(true, false, true))
    }
}
