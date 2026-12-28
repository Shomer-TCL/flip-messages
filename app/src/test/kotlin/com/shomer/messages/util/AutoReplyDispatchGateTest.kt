package com.shomer.messages.util

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class AutoReplyDispatchGateTest {
    private fun source(path: String) = listOf(File("src/main/$path"), File("app/src/main/$path"))
        .first { it.isFile }.readText()

    @Test fun uncertainAttemptNeverReplaysSameSourceAfterReopen() {
        val source = AutoReplyDispatchGate.token("mms", 33L, "provider", 1000L)
        val newer = AutoReplyDispatchGate.token("mms", 34L, "provider", 1000L)
        val fence = AutoReplyDispatchGate.Fence(source, 1000)
        val restored = AutoReplyDispatchGate.decode(fence.encode())
        assertEquals(fence, restored)
        assertFalse(AutoReplyDispatchGate.permitted(restored, source, 1_000_000, 10_000))
        assertFalse(AutoReplyDispatchGate.permitted(restored, newer, 10_999, 10_000))
        assertTrue(AutoReplyDispatchGate.permitted(restored, newer, 11_000, 10_000))
        assertFalse(AutoReplyDispatchGate.permitted(restored, newer, 999, 10_000))
        assertTrue(AutoReplyDispatchGate.withinCooldown(1000, 999, 10_000))
    }

    @Test fun onlyDurableCarrierHandoffCanConsumeQuotaOrRotate() {
        val policy = source("kotlin/com/shomer/messages/util/AutoReply.kt")
        val repo = source("kotlin/com/shomer/messages/data/Repo.kt")
        val decision = policy.substringAfter("internal fun decide(").substringBefore("internal fun arm(")
        assertFalse(decision.contains(".edit()"))
        val arm = policy.substringAfter("internal fun arm(").substringBefore("internal fun recordAccepted(")
        assertTrue(arm.contains("channelKey(\"pending\""))
        assertTrue(arm.contains("ar_loop_pending_"))
        assertFalse(arm.contains("ar_conv_"))
        assertFalse(arm.contains("ar_last_"))
        assertFalse(arm.contains("ar_rotate_idx"))
        val acceptance = policy.substringAfter("internal fun recordAccepted(")
        assertTrue(acceptance.contains("channelKey(\"last\""))
        assertTrue(acceptance.contains("ar_loop_last_"))
        assertTrue(acceptance.contains("channelKey(\"conv\""))
        assertTrue(acceptance.contains("ar_rotate_idx"))
        val evidence = source("kotlin/com/shomer/messages/data/LocalAdmissionEvidence.kt")
        val acceptedSetter = evidence.substringAfter("var acceptedId: Long? = null")
            .substringBefore("internal typealias ForwardWriteEvidence")
        val storeId = acceptedSetter.indexOf("field = value")
        val consume = acceptedSetter.indexOf("if (value != null) runCatching { durableAcceptance(value) }")
        assertTrue(storeId >= 0 && consume > storeId)
        assertTrue(repo.contains("durableArm = { check(AutoReply.arm(prefs, action)) }"))
        val handoff = repo.substringAfter("internal suspend fun dispatchHandoff(").substringBefore("private fun dispatchStatus")
        assertTrue(handoff.indexOf("db.dispatches().startHandoff(") in 0 until
            handoff.indexOf("AutoReply.recordAccepted("))
        assertTrue(handoff.indexOf("AutoReply.recordAccepted(") in 0 until handoff.indexOf("transport()"))
        val queue = repo.substringAfter("private suspend fun queueText(").substringBefore("private suspend fun queueAttachment(")
        val armAt = queue.indexOf("evidence?.started = true")
        val insertAt = queue.indexOf("db.messages().insert(msg)")
        val acceptAt = queue.indexOf("evidence?.acceptedId = id")
        assertTrue(armAt in 0 until insertAt && acceptAt > insertAt)
    }
    @Test fun sourceDestinationAndManualReplyChecksRunInTheOutboxTransaction() {
        val repo = source("kotlin/com/shomer/messages/data/Repo.kt")
        val dao = source("kotlin/com/shomer/messages/data/Db.kt")
        val admission = repo.substringAfter("autoReplyAdmission = {")
            .substringBefore("})")
        assertTrue(admission.contains("sameAutoReplySource(msg, latest)"))
        assertTrue(admission.contains("db.messages().newestForAutoReply(source.id)?.id == latest.id"))
        assertTrue(admission.contains("!db.messages().hasOutboundAfter(source.id, target.id, latest.id, latest.date)"))
        assertTrue(admission.contains("!target.isGroup"))
        assertTrue(admission.contains("target.matchesForwardTarget(destination)"))
        assertTrue(admission.contains("target.addressList().singleOrNull()"))
        assertTrue(admission.contains("AutoReply.decide(prefs, source, latest") && admission.contains("== action"))
        assertTrue(dao.contains("convoId IN (:sourceConvoId, :destinationConvoId)"))
        assertTrue(dao.contains("date = :sourceDate OR telephonyId IS NULL"))
        val queue = repo.substringAfter("private suspend fun queueText(").substringBefore("private suspend fun queueAttachment(")
        val transaction = queue.substringAfter("val accepted = db.withTransaction {").substringBefore("catch (_: StaleAutoReply)")
        assertTrue(transaction.indexOf("!autoReplyAdmission()") in 0 until transaction.indexOf("insertOutbox()"))
        assertTrue(queue.indexOf("evidence?.acceptedId = id") > queue.indexOf("} ?: return null"))
    }
}
