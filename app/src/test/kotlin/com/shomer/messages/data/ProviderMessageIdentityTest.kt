package com.shomer.messages.data

import org.junit.Assert.*
import org.junit.Test

class ProviderMessageIdentityTest {
    private fun sms(id: Long = 17, date: String = "100", line: String = "3",
        box: String = "1", body: String = "OK") = ProviderMessageIdentity.Snapshot(id, false,
        mapOf("date" to date, "date_sent" to "50", "sub_id" to line, "type" to box,
            "body" to body, "address" to "+15550001111"))

    private fun mms(id: Long = 17, carrier: String? = "carrier-a", txn: String? = "txn-a",
        box: String = "1", line: String = "3") = ProviderMessageIdentity.Snapshot(id, true,
        mapOf("date" to "100", "date_sent" to null, "sub_id" to line, "msg_box" to box,
            "m_type" to if (box == "1") "132" else "128", "m_id" to carrier, "tr_id" to txn, "ct_l" to null))

    @Test fun distinctIdenticalSmsRowsAndReusedIdsAreNotMatched() {
        val sameText = sms()
        assertNotEquals(sameText.fingerprint, sms(id = 18).fingerprint)
        assertNotEquals(sameText.fingerprint, sms(date = "101").fingerprint)
        assertNotEquals(sameText.fingerprint, sms(line = "4").fingerprint)
        assertNotEquals(sameText.fingerprint, sms(body = "ok").fingerprint)
        assertFalse(sms(id = 18).matchesVerified(sameText.fingerprint, expectedMine = false))
        assertFalse(sameText.matchesVerified(null, expectedMine = false))
        assertFalse(sameText.matchesVerified(sameText.fingerprint, expectedMine = true))
        assertTrue(sameText.matchesVerified(sameText.fingerprint, expectedMine = false))
    }

    @Test fun nativeStatusChangeDoesNotRenewOutgoingOwnership() {
        assertEquals(sms(box = "4").fingerprint, sms(box = "2").fingerprint)
        assertNotEquals(sms(box = "4").fingerprint, sms(box = "1").fingerprint)
        assertEquals(mms(carrier = null, box = "4").fingerprint, mms(box = "2").fingerprint)
        assertNotEquals(mms(box = "4").fingerprint, mms(box = "2", txn = "different").fingerprint)
    }

    @Test fun mmsNeedsStableTransportIdentityAndGuardBindsObservedFields() {
        val original = mms()
        val modified = mms(carrier = "carrier-b")
        assertNotEquals(original.fingerprint, modified.fingerprint)
        assertFalse(modified.matchesVerified(original.fingerprint, expectedMine = false))
        assertFalse(mms(carrier = null, txn = null).canDelete)
        val (where, args) = original.guard()
        assertTrue(where.contains("m_id = ?"))
        assertTrue(where.contains("date_sent IS NULL"))
        assertTrue(where.contains("msg_box = ?"))
        assertTrue(args.contains("carrier-a"))
    }

    @Test fun exactPduReplayRetainsOrderedBytesAndReceivingLine() {
        val pdu = arrayOf(byteArrayOf(1, 2), byteArrayOf(3))
        val fingerprint = ProviderMessageIdentity.incomingSmsDigest(3, "3gpp", pdu)
        assertNotNull(fingerprint)
        assertEquals(fingerprint, ProviderMessageIdentity.incomingSmsDigest(3, "3gpp", pdu.copyOf()))
        assertNotEquals(fingerprint, ProviderMessageIdentity.incomingSmsDigest(4, "3gpp", pdu))
        assertNotEquals(fingerprint, ProviderMessageIdentity.incomingSmsDigest(3, "3gpp", pdu.reversedArray()))
        assertNotEquals(fingerprint, ProviderMessageIdentity.incomingSmsDigest(3, "3gpp2", pdu))
        assertNotEquals(fingerprint, ProviderMessageIdentity.incomingSmsDigest(3, "3gpp",
            arrayOf(byteArrayOf(1), byteArrayOf(2, 3))))
        assertNull(ProviderMessageIdentity.incomingSmsDigest(-1, "3gpp", pdu))
        assertNull(ProviderMessageIdentity.incomingSmsDigest(3, "3gpp", arrayOf("not a PDU")))
    }
}
