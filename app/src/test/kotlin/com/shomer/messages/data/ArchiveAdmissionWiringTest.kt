package com.shomer.messages.data

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Regression guards for the real admission paths. A generic summary refresh,
 * restore or status callback must not acquire a new archive wake-up authority. */
class ArchiveAdmissionWiringTest {
    private fun source(name: String): String {
        val relative = "src/main/kotlin/com/shomer/messages/data/$name"
        return listOf(File(relative), File("app/$relative")).first { it.isFile }.readText()
    }

    @Test fun archiveChangeIsGuardedByTheExactMessageAndCurrentFlags() {
        val dao = source("Db.kt").substringBefore("suspend fun unarchiveForNewMessage")
            .substringAfterLast("@Query")
        for (condition in listOf("archived = 1", "muted = 0", "hidden = 0",
            "m.id = :messageId", "m.convoId = conversations.id", "m.deletedAt IS NULL",
            "m.scheduledAt IS NULL", "m.blockedByKeyword = 0", "m.mmsIncomplete = 0",
            "conversations.filtered = 0", "conversations.walled = 1",
            "m.isMine = 0", "m.filterPass = 1", "m.filterCode != ''")) {
            assertTrue(condition, dao.contains(condition))
        }
    }

    @Test fun onlyNewAdmissionTransactionsCanBringBackAnArchivedChat() {
        val repo = source("Repo.kt")
        val incomingSms = repo.substringBefore("// ============================== Auto-reply")
        val smsInsert = incomingSms.substringAfterLast("db.messages().insert(msg)")
        assertTrue(smsInsert.contains("unarchiveForNewMessage(inserted)"))

        val mms = repo.substringAfter("private suspend fun finishIncomingMms(")
            .substringBefore("suspend fun retryIncompleteMms(")
        assertTrue(mms.indexOf("claimIncomingNotice") in 0 until mms.indexOf("unarchiveForNewMessage"))
        assertTrue(mms.indexOf("db.withTransaction") in 0 until mms.indexOf("claimIncomingNotice"))

        val queue = repo.substringAfter("private suspend fun queueText(")
            .substringBefore("suspend fun sendAttachment(")
        assertTrue(queue.contains("unarchiveForNewMessage(inserted)"))
        val attachment = repo.substringAfter("private suspend fun queueAttachment(")
            .substringBefore("private val outgoingRecovery")
        assertTrue(attachment.contains("unarchiveForNewMessage(messageId)"))

        val schedule = repo.substringAfter("private suspend fun claimScheduledSend(")
            .substringBefore("fun rescheduleAllAlarms()")
        assertTrue(schedule.indexOf("claimScheduled(") in 0 until schedule.indexOf("unarchiveForNewMessage(messageId)"))
        assertEquals(5, Regex("unarchiveForNewMessage\\(").findAll(repo).count())
    }
}
