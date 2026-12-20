package com.shomer.messages.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeReadProjectionTest {
    @Test fun exactIncomingSmsAndAtomicRowGuard() {
        val sms = ProviderMessageIdentity.Snapshot(7, false, mapOf(
            "date" to "1200", "address" to "5551234", "body" to "fixture", "type" to "1", "sub_id" to "2"))
        val target = NativeReadTarget(5, 1, 7, false, sms.fingerprint)
        assertTrue(target.exactIncoming(sms))
        assertFalse(target.copy(telephonyId = 8).exactIncoming(sms))
        assertFalse(target.copy(telephonyIsMms = true).exactIncoming(sms))
        assertFalse(target.copy(providerFingerprint = null).exactIncoming(sms))
        assertFalse(target.exactIncoming(sms.copy(cells = sms.cells + ("body" to "other message"))))
        assertFalse(target.exactIncoming(sms.copy(cells = sms.cells + ("type" to "2"))))
        val (where, args) = sms.guard()
        assertTrue(where.contains("type = ?") && where.contains("body = ?"))
        assertTrue(args.contains("fixture"))
    }

    @Test fun onlyCompletedIncomingMmsIsEligible() {
        val snapshot = ProviderMessageIdentity.Snapshot(4, true, mapOf(
            "date" to "83", "msg_box" to "1", "m_type" to "132", "tr_id" to "fixture-id"))
        val stub = snapshot.copy(cells = snapshot.cells + ("m_type" to "130"))
        assertTrue(NativeReadTarget(5, 1, 4, true, snapshot.fingerprint).exactIncoming(snapshot))
        assertFalse(NativeReadTarget(5, 1, 4, true, stub.fingerprint).exactIncoming(stub))
    }

    @Test fun deferredWorkDoesNotApplyAfterLocalUndoOrRowReplacement() {
        val target = NativeReadTarget(8, 1, 7, false, "alpha")
        val row = MessageEntity(id = 8, convoId = 1, address = "5551234", body = "fixture",
            date = 1234, isMine = false, telephonyId = 7, providerFingerprint = "alpha", status = MsgStatus.RECEIVED)
        assertTrue(target.stillRead(row))
        assertFalse(target.stillRead(row.copy(read = false)))
        assertFalse(target.stillRead(row.copy(deletedAt = 1235L)))
        assertFalse(target.stillRead(row.copy(blockedByKeyword = true)))
        assertFalse(target.stillRead(row.copy(providerFingerprint = "beta")))
        assertFalse(target.stillRead(row.copy(convoId = 2)))
    }
}
