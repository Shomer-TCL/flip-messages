package com.shomer.messages.ui

import org.junit.Assert.*
import org.junit.Test

class ForwardJournalTest {
    private val job = ForwardJob(4, 8)

    @Test fun restartReportsArmedUnknownAndNeverRetriesIt() {
        val decoded = ForwardJournalState.valueOf("ARMED")
        assertEquals(ForwardRejection.QUEUE_UNKNOWN, decoded.result(job, null).rejection)
        assertFalse(decoded.result(job, null).mayRetry)
        assertFalse(decoded.mayRetry)
    }

    @Test fun acceptedIdSurvivesRestartAndCannotBeRetried() {
        val decoded = ForwardJournalState.valueOf("ACCEPTED")
        assertEquals(123L, decoded.result(job, 123).queuedId)
        assertFalse(decoded.result(job, 123).mayRetry)
        assertFalse(decoded.result(job, null).mayRetry)
    }

    @Test fun retrySetContainsOnlyNeverWrittenOrKnownFailures() {
        assertEquals(setOf(ForwardJournalState.NEW, ForwardJournalState.REJECTED,
            ForwardJournalState.UNAVAILABLE, ForwardJournalState.ATTACHMENT_LIMIT),
            ForwardJournalState.values().filter { it.mayRetry }.toSet())
        assertEquals(ForwardRejection.NOT_QUEUED, ForwardJournalState.NEW.result(job, null).rejection)
        assertFalse(ForwardJournalState.UNKNOWN.result(job, null).mayRetry)
    }

    @Test fun fingerprintHasUnambiguousUTF8FieldBoundaries() {
        assertNotEquals(forwardFingerprint("a", "bc"), forwardFingerprint("ab", "c"))
        assertNotEquals(forwardFingerprint("א", "😀"), forwardFingerprint("א😀"))
        assertNotEquals(forwardFingerprint(""), forwardFingerprint())
        assertEquals(forwardFingerprint("א", ""), forwardFingerprint("א", ""))
    }
}
