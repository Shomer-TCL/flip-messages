package com.shomer.messages.sms

import org.junit.Assert.*
import org.junit.Test

class MmsDownloadPolicyTest {
    @Test fun carrierReservationsStayBoundedAndExactBySim() {
        assertTrue(MmsDownloadPolicy.hasCapacity(5, emptyList()))
        assertFalse(MmsDownloadPolicy.hasCapacity(-1, emptyList()))
        assertFalse(MmsDownloadPolicy.hasCapacity(5, listOf(5)))
        assertTrue(MmsDownloadPolicy.hasCapacity(6, listOf(5)))
        assertFalse(MmsDownloadPolicy.hasCapacity(7, listOf(5,6)))
    }
    @Test fun carrierIdentityIncludesExactLocationAndReceivingSim() {
        val row = MmsDownloadPolicy.Source(1, 5, "first", "tx", 42)
        assertTrue(row.carrierMatch(row.copy(id = 9)))
        assertFalse(row.carrierMatch(row.copy(sim = 6)))
        assertFalse(row.carrierMatch(row.copy(location = "second")))
        assertFalse(row.carrierMatch(row.copy(transaction = "other")))
        assertFalse(row.copy(sim = -1).carrierMatch(row.copy(sim = -1)))
    }

    @Test fun failureBacksOffThenOffersManualAfterFiniteAutomaticBudget() {
        val now = 1_000L
        val pending = MmsDownloadPolicy.claim(null, now, "first", automatic = true)
        assertEquals(MmsDownloadPolicy.Decision.ACTIVE, MmsDownloadPolicy.decision(pending, now, true))
        val failed = MmsDownloadPolicy.fail(pending, now + 1)
        assertEquals(MmsDownloadPolicy.Decision.SHOW_STUB, MmsDownloadPolicy.decision(failed, now + 1, true))
        assertEquals(MmsDownloadPolicy.Decision.START, MmsDownloadPolicy.decision(failed, failed.until, true))
        val second = MmsDownloadPolicy.claim(failed, failed.until, "second", automatic = true)
        val exhausted = MmsDownloadPolicy.fail(second, failed.until + 1)
        assertEquals(MmsDownloadPolicy.Decision.SHOW_STUB, MmsDownloadPolicy.decision(exhausted, exhausted.until, true))
        assertEquals(MmsDownloadPolicy.Decision.START, MmsDownloadPolicy.decision(exhausted, exhausted.until, false))
        assertEquals(exhausted.count, MmsDownloadPolicy.claim(exhausted, exhausted.until, "manual", false).count)
    }

    @Test fun anExpiredAttemptCanBeReclaimedButActiveAttemptIsNotDuplicated() {
        val pending = MmsDownloadPolicy.claim(null, 100, "token", true)
        assertEquals(MmsDownloadPolicy.Decision.ACTIVE, MmsDownloadPolicy.decision(pending, pending.until - 1, false))
        assertEquals(MmsDownloadPolicy.Decision.START, MmsDownloadPolicy.decision(pending, pending.until, true))
    }
    @Test fun onlyExactManualCompletionSilencesAndAutomaticRetryClearsManualFlag() {
        val manual = MmsDownloadPolicy.claim(null, 100L, "picked", automatic = false)
        val auto = MmsDownloadPolicy.claim(null, 100L, "background", automatic = true)
        assertTrue(MmsDownloadPolicy.matchesManualResult(manual, "picked"))
        assertFalse(MmsDownloadPolicy.matchesManualResult(manual, "background"))
        assertFalse(MmsDownloadPolicy.matchesManualResult(auto, "background"))
        assertFalse(MmsDownloadPolicy.matchesManualResult(null, "picked"))
        val failed = MmsDownloadPolicy.fail(manual, 101L)
        assertFalse(MmsDownloadPolicy.matchesManualResult(failed, "picked"))
        assertFalse(MmsDownloadPolicy.claim(failed, failed.until, "retry", true).manual)
    }
}
