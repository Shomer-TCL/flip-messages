package com.shomer.messages.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomToneGrantTest {
    @Test fun aPreviouslyPersistedReadGrantIsEnough() {
        var requests = 0
        assertTrue(keepCustomTone({ requests++ }, { true }))
        assertEquals(0, requests)
    }

    @Test fun aNewlyPersistedGrantMayReplacePreviousTone() {
        var persisted = false
        assertTrue(keepCustomTone({ persisted = true }, { persisted }))
    }

    @Test fun rejectedOrTransientOnlyGrantDoesNotReplacePreviousTone() {
        assertFalse(keepCustomTone({ throw SecurityException("provider rejected") }, { false }))
        assertFalse(keepCustomTone({}, { false }))
    }
}
