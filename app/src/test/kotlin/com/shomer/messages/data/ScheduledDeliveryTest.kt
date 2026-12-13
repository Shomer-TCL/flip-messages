package com.shomer.messages.data

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ScheduledDeliveryTest {
    private fun source(path: String) = listOf(File("src/main/$path"), File("app/src/main/$path"))
        .first { it.isFile }.readText()

    @Test fun cutoffIsInclusiveAndNeverSendsFutureMessages() {
        val now = 1_600_000_000_000L
        val earliest = ScheduledDelivery.earliestAutomatic(now)
        assertEquals(now - 15 * 60_000L, earliest)
        assertEquals(ScheduledDelivery.Decision.WAIT, ScheduledDelivery.decision(now + 1, now))
        assertEquals(ScheduledDelivery.Decision.SEND, ScheduledDelivery.decision(now, now))
        assertEquals(ScheduledDelivery.Decision.SEND, ScheduledDelivery.decision(earliest, now))
        assertEquals(ScheduledDelivery.Decision.HOLD, ScheduledDelivery.decision(earliest - 1, now))
        assertEquals(ScheduledDelivery.Decision.HOLD, ScheduledDelivery.decision(now - 3 * 86_400_000L, now))
    }

    @Test fun bootAndAlarmUseSameHoldAndSqlAllowsExplicitClaimOnlyForPausedSchedules() {
        val repo = source("kotlin/com/shomer/messages/data/Repo.kt")
        val db = source("kotlin/com/shomer/messages/data/Db.kt")
        assertTrue(repo.contains("fireScheduled(messageId: Long) = claimScheduledSend(messageId, sendNow = false)"))
        assertTrue(repo.contains("if (at <= now) fireScheduled(m.id)"))
        assertTrue(repo.contains("holdMissedSchedule(messageId, claimEarliest)"))
        assertTrue(db.contains("(:sendNow AND status IN (6, 13))"))
        assertTrue(db.contains("status = 6 AND scheduledAt BETWEEN :earliest AND :date"))
        assertTrue(db.contains("SELECT * FROM messages WHERE status = 6 AND deletedAt IS NULL"))
    }
}
