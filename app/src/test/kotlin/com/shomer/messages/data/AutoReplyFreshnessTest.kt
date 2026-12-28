package com.shomer.messages.data

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class AutoReplyFreshnessTest {
    @Test fun elapsedDeadlineIncludesOnlyConfiguredDelayAndAdmissionGrace() {
        val start = 100_000L
        assertTrue(AutoReplyFreshness.canAccept(start, start + 30_000L, 0))
        assertFalse(AutoReplyFreshness.canAccept(start, start + 30_001L, 0))
        assertTrue(AutoReplyFreshness.canAccept(start, start + 150_000L, 120_000L))
        assertFalse(AutoReplyFreshness.canAccept(start, start + 150_001L, Long.MAX_VALUE))
        assertFalse(AutoReplyFreshness.canAccept(start, start - 1, 120_000))
        assertFalse(AutoReplyFreshness.canAccept(start, start + 8 * 60 * 60 * 1_000, 120_000))
    }

    @Test fun admissionBudgetIncludesCoroutineDelayLockWaitAndOutboxWork() {
        val path = "kotlin/com/shomer/messages/data/Repo.kt"
        val repo = listOf(File("src/main/$path"), File("app/src/main/$path")).first { it.isFile }.readText()
        val callback = repo.substringAfter("fun maybeAutoReply(").substringBefore("private fun sameAutoReplySource")
        val receiverPath = "kotlin/com/shomer/messages/sms/Receivers.kt"
        val receiver = listOf(File("src/main/$receiverPath"), File("app/src/main/$receiverPath")).first { it.isFile }.readText()
        assertTrue(receiver.indexOf("val receivedAt = android.os.SystemClock.elapsedRealtime()") in
            0 until receiver.indexOf("goAsync()"))
        assertTrue(callback.contains("ticket.ready("))
        assertTrue(callback.contains("AutoReplyAlarm.schedule("))
        assertTrue(callback.contains("autoReplyFresh = ::isFresh"))
        val queue = repo.substringAfter("private suspend fun queueText(").substringBefore("private suspend fun queueAttachment")
        val arm = queue.indexOf("evidence?.started = true")
        val insert = queue.indexOf("db.messages().insert(msg)")
        assertTrue(queue.substring(arm, insert).contains("throw StaleAutoReply()"))
        val inTransaction = queue.substringAfter("val accepted = db.withTransaction").substringBefore("catch (_: StaleAutoReply)")
        assertTrue(inTransaction.indexOf("val inserted = insertOutbox()") in
            0 until inTransaction.indexOf("throw StaleAutoReply()"))
        assertTrue(queue.indexOf("evidence?.acceptedId = id") > queue.indexOf("catch (_: StaleAutoReply)"))
        assertTrue(queue.contains("Sender.sendSmsAwaitHandoff("))
        assertTrue(queue.contains("Sender.sendMmsAwaitHandoff("))
        assertTrue(queue.contains("recoverOutgoingMessage(id)"))
    }
}
