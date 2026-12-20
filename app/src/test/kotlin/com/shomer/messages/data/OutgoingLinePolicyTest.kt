package com.shomer.messages.data

import org.junit.Assert.*
import org.junit.Test

class OutgoingLinePolicyTest {
    @Test fun onlyActiveConfiguredDefaultOrSingleUnambiguousLineCanBePinned() {
        assertEquals(22, OutgoingLinePolicy.select(22, listOf(11, 22), false))
        assertNull(OutgoingLinePolicy.select(99, listOf(11, 22), false))
        assertNull(OutgoingLinePolicy.select(99, listOf(11), false))
        assertNull(OutgoingLinePolicy.select(-1, listOf(11, 22), false))
        assertEquals(11, OutgoingLinePolicy.select(Int.MAX_VALUE, listOf(11), false))
        assertNull(OutgoingLinePolicy.select(99, emptyList(), false))
    }

    @Test fun retryOrDelayedSendNeverFallsBackToAnotherLiveLine() {
        assertTrue(OutgoingLinePolicy.reusable(11, listOf(22, 11), false))
        assertFalse(OutgoingLinePolicy.reusable(11, listOf(22), false))
        assertFalse(OutgoingLinePolicy.reusable(-1, listOf(22), false))
        assertFalse(OutgoingLinePolicy.reusable(Int.MAX_VALUE, listOf(Int.MAX_VALUE), false))
        assertTrue(OutgoingLinePolicy.reusable(OutgoingLinePolicy.LEGACY_SINGLE_LINE, emptyList(), true))
    }
}
