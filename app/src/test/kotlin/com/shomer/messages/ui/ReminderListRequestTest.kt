package com.shomer.messages.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderListRequestTest {
    @Test fun stopAndResumeCannotRenderAnOlderList() {
        val request = ReminderListRequest()
        val old = request.begin()
        var cancelled = 0
        request.attach(old) { cancelled++ }
        assertTrue(request.canPresent(old, started = true))
        request.invalidate()
        assertEquals(1, cancelled)
        assertFalse(request.canPresent(old, started = false))
        assertFalse(request.canPresent(old, started = true))
    }

    @Test fun onlyLatestListCanRenderOrClearCurrentRequest() {
        val request = ReminderListRequest()
        val old = request.begin()
        var oldCancelled = 0
        request.attach(old) { oldCancelled++; request.finish(old) }
        val latest = request.begin()
        assertEquals(1, oldCancelled)
        assertFalse(request.canPresent(old, started = true))
        request.finish(old)
        assertTrue(request.canPresent(latest, started = true))
    }

    @Test fun completionClearsOwnershipAndAllowsOrdinaryReopen() {
        val request = ReminderListRequest()
        val first = request.begin()
        var cancelled = false
        request.attach(first) { cancelled = true }
        assertFalse(request.canPresent(first, started = false))
        assertTrue(request.canPresent(first, started = true))
        request.finish(first)
        assertFalse(request.canPresent(first, started = true))
        val next = request.begin()
        assertFalse(cancelled)
        assertTrue(request.canPresent(next, started = true))
    }
}
