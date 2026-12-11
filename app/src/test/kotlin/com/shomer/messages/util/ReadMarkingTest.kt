package com.shomer.messages.util

import org.junit.Assert.assertEquals
import org.junit.Test

class ReadMarkingTest {
    @Test fun reactionDoesNotAdvanceOrdinaryUnreadCutoff() {
        val dates = mapOf(1L to 10L, 2L to 20L, 3L to 30L, 4L to 31L)
        val hidden = mapOf(3L to 1L, 4L to 2L)
        assertEquals(listOf(3L), ReadMarking.hiddenIdsForAnchor(hidden, dates, 10L, 1L))
        assertEquals(setOf(3L, 4L), ReadMarking.hiddenIdsForAnchor(hidden, dates, 20L, 2L).toSet())
    }

    @Test fun equalDatesUseIdAndUnknownTargetsStayUnread() {
        val dates = mapOf(1L to 17L, 2L to 17L)
        assertEquals(listOf(3L), ReadMarking.hiddenIdsForAnchor(
            mapOf(3L to 1L, 4L to 2L, 5L to 99L), dates, 17L, 1L))
    }
}
