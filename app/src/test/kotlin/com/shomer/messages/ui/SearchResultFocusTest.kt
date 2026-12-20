package com.shomer.messages.ui

import org.junit.Assert.*
import org.junit.Test

class SearchResultFocusTest {
    @Test fun hardwareRepeatsDoNotReplaceAnOutstandingFocusTicket() {
        val focus = SearchResultFocus()
        focus.enterResults()
        val posted = focus.acquire(1, searchFocused = true) { true }!!
        repeat(20) {
            focus.enterResults()
            assertNull(focus.acquire(1, searchFocused = true) { true })
            assertTrue(focus.isCurrent(posted))
        }
        focus.complete(posted)
        assertFalse(focus.isCurrent(posted))
    }

    @Test fun emptyResultsConsumeDownRatherThanStealingFocusOnAnUnrelatedInsert() {
        val focus = SearchResultFocus()
        focus.enterResults()
        assertNull(focus.acquire(null, searchFocused = true) { false })
        focus.rerender()
        assertNull(focus.acquire(2, searchFocused = true) { true })
    }

    @Test fun rerenderRebindsStableIdWithoutLettingOldLayoutCancelNewTicket() {
        val focus = SearchResultFocus()
        focus.restore(12)
        val old = focus.acquire(1, searchFocused = true) { true }!!
        focus.rerender()
        val current = focus.acquire(6, searchFocused = true) { true }!!
        assertEquals(12L, current.id)
        assertFalse(focus.isCurrent(old))
        focus.complete(old)
        assertTrue(focus.isCurrent(current))
    }

    @Test fun losingWindowDropsExplicitDownButPreservesAnIntentionalReturnAnchor() {
        val focus = SearchResultFocus()
        focus.enterResults()
        val pending = focus.acquire(2, searchFocused = true) { true }!!
        focus.pause()
        assertFalse(focus.isCurrent(pending))
        assertNull(focus.acquire(2, searchFocused = true) { true })
        focus.restore(3)
        focus.pause()
        assertEquals(3L, focus.acquire(2, searchFocused = false) { true }?.id)
    }

    @Test fun departedInputAndMissingAnchorBothCancelCleanly() {
        val focus = SearchResultFocus()
        focus.enterResults()
        assertNull(focus.acquire(1, searchFocused = false) { true })
        assertNull(focus.acquire(1, searchFocused = true) { true })
        focus.restore(2)
        assertNull(focus.acquire(1, searchFocused = true) { it == 1L })
        assertNull(focus.restoreId)
    }
}
