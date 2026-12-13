package com.shomer.messages.util

import org.junit.Assert.*
import org.junit.Test

class ReadMarkingTest {
    @Test fun partialSliversAndOffscreenRowsStayUnread() {
        assertFalse(ReadMarking.isMeaningfullyVisible(90, 140, 0, 100))
        assertFalse(ReadMarking.isMeaningfullyVisible(-80, -1, 0, 100))
        assertFalse(ReadMarking.isMeaningfullyVisible(0, 20, 0, 0))
        assertTrue(ReadMarking.isMeaningfullyVisible(75, 125, 0, 100))
        assertTrue(ReadMarking.isMeaningfullyVisible(-500, 500, 0, 100))
    }

    @Test fun jumpingToAResultNeverMarksTheUnseenPrefixOrLaterUnrelatedRows() {
        assertEquals(setOf(5L, 7L), ReadMarking.exactIncoming(
            setOf(5L), setOf(5L), mapOf(7L to 5L, 8L to 3L, 9L to 5L), setOf(1L, 2L, 3L, 5L, 7L, 8L)))
    }

    @Test fun reactionToVisibleOutgoingMessageCanBeReadWithoutTreatingItsParentAsIncoming() {
        assertEquals(setOf(20L), ReadMarking.exactIncoming(
            emptySet(), setOf(10L), mapOf(20L to 10L, 21L to 11L), setOf(20L, 21L)))
    }
}
