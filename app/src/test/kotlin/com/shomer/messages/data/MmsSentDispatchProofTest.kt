package com.shomer.messages.data

import com.shomer.messages.data.MmsSentDispatchProof.Result
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class MmsSentDispatchProofTest {
    private fun sent(id: Long = 31, box: String = "2", type: String = "128", line: String = "3") =
        ProviderMessageIdentity.Snapshot(id, true, mapOf(
            "date" to "100", "date_sent" to null, "m_type" to type, "tr_id" to "fixture-transaction",
            "ct_l" to null, "sub_id" to line, "m_id" to "fixture-carrier-id", "msg_box" to box
        ))

    private fun attempt(snapshot: ProviderMessageIdentity.Snapshot = sent(), owner: Long = 42,
                        token: String = "previous", target: String = "recipient-a", parts: String = "Y",
                        handoff: Int = DispatchPolicy.HANDOFF_STARTED) =
        OutgoingDispatch(owner, target, token, true, parts, ".", providerId = snapshot.id,
            handoffState = handoff, providerFingerprint = snapshot.fingerprint)

    @Test fun oldNonPrimaryCompletedAttemptRemainsExactWithoutAnyLegacyMap() {
        val native = sent()
        val old = attempt(native)
        val result = MmsSentDispatchProof.resolve(listOf(old), native, "recipient-a") { it }
        assertEquals(Result.Exact(old), result)
        assertTrue(MmsSentDispatchProof.ownsCurrent(old, "newer-retry"))
        assertTrue(MmsSentDispatchProof.sameAttempt(old, old.copy(delivered = "Y")))
        assertFalse(MmsSentDispatchProof.sameAttempt(old, old.copy(token = "different")))
        assertFalse(MmsSentDispatchProof.ownsCurrent(old.copy(sent = "."), "newer-retry"))
        assertFalse(MmsSentDispatchProof.ownsCurrent(old, ""))
        assertTrue(MmsSentDispatchProof.ownsCurrent(old.copy(sent = "."), "previous"))
    }

    @Test fun ambiguityWrongRecipientAndPreparedClaimNeverFallBackToLegacy() {
        val native = sent()
        val old = attempt(native)
        fun resolve(rows: List<OutgoingDispatch>, recipient: String? = "recipient-a") =
            MmsSentDispatchProof.resolve(rows, native, recipient) { it }
        assertEquals(Result.NoLedger, resolve(emptyList()))
        assertEquals(Result.Refused, resolve(listOf(old, old.copy(messageId = 43))))
        assertEquals(Result.Refused, resolve(listOf(old, old.copy(token = "second-attempt"))))
        assertEquals(Result.Refused, resolve(listOf(old), "recipient-b"))
        assertEquals(Result.Refused, resolve(listOf(old.copy(handoffState = DispatchPolicy.PREPARED))))
        assertEquals(Result.Refused, resolve(listOf(old.copy(providerFingerprint = "not-exact"))))
        assertEquals(Result.Exact(old.copy(target = "")), resolve(listOf(old.copy(target = "")), "recipient-b"))
        // Echo lookup does not need a recipient but still needs exact ownership and handoff.
        assertEquals(Result.Exact(old), resolve(listOf(old), recipient = null))
        assertEquals(Result.Refused, resolve(listOf(old, old.copy(messageId = 44)), recipient = null))
    }

    @Test fun staleNativeBoxTypeOrLineCannotBeAReceiptOrEchoProof() {
        val native = sent()
        assertTrue(MmsSentDispatchProof.verifiedSent(native, "fixture-carrier-id", 3))
        assertFalse(MmsSentDispatchProof.verifiedSent(sent(box = "4"), "fixture-carrier-id", 3))
        assertFalse(MmsSentDispatchProof.verifiedSent(sent(type = "132"), "fixture-carrier-id", 3))
        assertFalse(MmsSentDispatchProof.verifiedSent(sent(line = "4"), "fixture-carrier-id", 3))
        assertFalse(MmsSentDispatchProof.verifiedSent(native, "different-id", 3))
        assertEquals(Result.Refused, MmsSentDispatchProof.resolve(listOf(attempt(native)), sent(box = "4"), null) { it })
    }

    @Test fun actualReceiptAndOwnSimEchoResolveDurableLedgerBeforeLegacyAndRecheckInsideTransaction() {
        val path = "src/main/kotlin/com/shomer/messages/data/Repo.kt"
        val repo = listOf(File(path), File("app/$path")).first { it.isFile }.readText()
        val lookup = repo.substringAfter("private suspend fun resolveSentDispatch(")
            .substringBefore("private suspend fun matchingMmsIdentity(")
        assertTrue(lookup.contains("db.dispatches().byProvider(true, sent.id, sent.fingerprint)"))
        val receipt = repo.substringAfter("private suspend fun handleMmsIndication(").substringBefore("private suspend fun appendDeliveryDebug")
        assertTrue(receipt.indexOf("resolveSentDispatch(sent, recipient)") in 0 until receipt.indexOf("BroadcastCopies.messageIdFor"))
        assertTrue(receipt.indexOf("val freshSent = ProviderMessageIdentity.read") in 0 until receipt.indexOf("db.withTransaction"))
        assertTrue(receipt.indexOf("resolveSentDispatch(freshSent, recipient)") > receipt.indexOf("db.withTransaction"))
        assertTrue(receipt.contains("MmsSentDispatchProof.sameAttempt("))
        assertTrue(receipt.contains("MmsSentDispatchProof.ownsCurrent("))
        val echo = repo.substringAfter("private suspend fun matchingMmsIdentity(").substringBefore("private suspend fun linkedProviderRow(")
        assertTrue(echo.contains("if (sentOnly && matches.size != 1) return false"))
        assertTrue(echo.indexOf("resolveSentDispatch(candidate)") in 0 until echo.indexOf("linkedProviderRow(candidate)"))
        assertTrue(repo.contains("PhoneUtils.normalize(wireSender) in simOwnNumbers &&"))
    }
}
