package com.shomer.messages.data

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking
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
        assertTrue(repo.contains("if (!futureOnly) fireScheduled(m.id)"))
        assertTrue(repo.contains("holdMissedSchedule(messageId, claimEarliest)"))
        assertTrue(db.contains("(:sendNow AND status IN (6, 13, 14))"))
        assertTrue(db.contains("status = 6 AND scheduledAt BETWEEN :earliest AND :date"))
        assertTrue(db.contains("SELECT * FROM messages WHERE status = 6 AND deletedAt IS NULL"))
    }
    @Test fun rearmFailureDoesNotSkipLaterItemsAndCancellationStillStops() {
        runBlocking {
            val caught = mutableListOf<Int>()
            val armed = mutableListOf<Int>()
            ScheduledDelivery.eachIsolated(listOf(1, 2, 3), { i, _ -> caught += i }) {
                if (it == 2) throw IllegalStateException("alarm failed")
                armed += it
            }
            assertEquals(listOf(1, 3), armed)
            assertEquals(listOf(2), caught)
            try {
                ScheduledDelivery.eachIsolated(listOf(4, 5), { i, _ -> caught += i }) {
                    throw kotlinx.coroutines.CancellationException()
                }
                fail("callback cancellation must propagate")
            } catch (_: kotlinx.coroutines.CancellationException) {}
            assertEquals(listOf(2), caught)
        }
    }

    @Test fun rollbackAtEitherClockReadRearmsTheExactPendingRowWithoutDispatch() {
        val repo = source("kotlin/com/shomer/messages/data/Repo.kt")
        val claim = repo.substringAfter("private suspend fun claimScheduledSend(").substringBefore("fun rescheduleAllAlarms")
        assertEquals(2, "earlyAlarmAt = at".toRegex().findAll(claim).count())
        assertTrue(claim.indexOf("earlyAlarmAt?.let { rearmPendingAlarm(messageId, it) }") in
            0 until claim.indexOf("Sender.sendMms"))
        val rearm = repo.substringAfter("private suspend fun rearmPendingAlarm(")
            .substringBefore("enum class ScheduleAlarmRetry")
        assertTrue(rearm.contains("scheduleWriteMutex.withLock"))
        assertTrue(rearm.contains("db.withTransaction"))
        assertTrue(rearm.contains("live.status != MsgStatus.SCHEDULED"))
        assertTrue(rearm.contains("live.scheduledAt != at"))
        assertTrue(rearm.contains("setAlarm(messageId, at)"))
        assertFalse(rearm.contains("claimScheduled"))
        assertFalse(rearm.contains("restoreScheduleAlarm"))
    }

    @Test fun failedAlarmIsVisibleAndOnlyAnExplicitRetryCanRearm() {
        val repo = source("kotlin/com/shomer/messages/data/Repo.kt")
        val db = source("kotlin/com/shomer/messages/data/Db.kt")
        val ui = source("kotlin/com/shomer/messages/ui/ThreadActivity.kt")
        assertTrue(db.contains("status = 14"))
        assertTrue(db.contains("scheduledAt = :at AND scheduledAt > :now"))
        assertTrue(repo.contains("db.messages().markScheduleAlarmFailed(messageId, at)"))
        assertTrue(repo.contains("if (db.messages().restoreScheduleAlarm(messageId, at, now) != 1)"))
        assertTrue(ui.contains("retryScheduledAlarm(m.id)"))
    }
}
