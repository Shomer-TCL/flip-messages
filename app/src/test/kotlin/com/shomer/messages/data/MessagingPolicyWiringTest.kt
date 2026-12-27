package com.shomer.messages.data

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class MessagingPolicyWiringTest {
    private fun source(name: String): String {
        val path = "src/main/kotlin/$name"
        return listOf(File(path), File("app/$path")).first { it.isFile }.readText()
    }
    @Test fun everyCarrierAdmissionAndRetryChecksTheLivePolicy() {
        val repo = source("com/shomer/messages/data/Repo.kt")
        fun block(a: String, b: String) = repo.substringAfter(a).substringBefore(b)
        for ((a,b) in listOf(
            "private suspend fun queueText(" to "suspend fun sendAttachment(",
            "private suspend fun queueAttachment(" to "private val outgoingRecovery",
            "private suspend fun scheduleMessageInternal(" to "suspend fun cancelScheduled(",
            "private suspend fun claimScheduledSend(" to "fun rescheduleAllAlarms()",
            "suspend fun retry(messageId" to "// ---- scheduled ----")) {
            val body = block(a,b)
            assertTrue(a, body.contains("allowOutgoingOrExplain("))
            assertTrue(a, body.contains("chatFilterMutex.withLock"))
        }
        assertTrue(block("suspend fun armAutomaticRetry(", "suspend fun retry(messageId").contains("m.policyRevoked"))
        assertTrue(block("private suspend fun updateChatFilter(", "fun applyChatFilterSoon()").contains("markPolicyRevoked"))
    }

    @Test fun transportRunsOnlyThroughExactHandoffAndAutoReplyCannotReplay() {
        val repo = source("com/shomer/messages/data/Repo.kt")
        val sender = source("com/shomer/messages/sms/Sender.kt")
        val mms = source("com/klinker/android/send_message/SystemMmsSender.kt")
        val handoff = repo.substringAfter("internal suspend fun dispatchHandoff(").substringBefore("private fun dispatchStatus")
        assertTrue(handoff.indexOf("chatFilterMutex.withLock") in 0 until handoff.indexOf("transport()"))
        assertTrue(handoff.contains("m.policyRevoked"))
        assertTrue(handoff.contains("exactAutoReplyAllowed("))
        assertTrue(handoff.indexOf("startHandoff(") in 0 until handoff.indexOf("transport()"))
        assertTrue(sender.contains("repo.dispatchHandoff(messageId, dest, token, listOf(dest), text)"))
        assertTrue(sender.contains("repo.dispatchHandoff(messageId, target, token, to, text, transmit)"))
        assertTrue(mms.indexOf("if (!handoff {") in 0 until mms.indexOf(".sendMultimediaMessage("))
        assertTrue(repo.contains("autoReplyPermits.remove(m.id)"))
        assertTrue(repo.contains("m.automatedReply || (automatic && m.policyRevoked)"))
    }
}
