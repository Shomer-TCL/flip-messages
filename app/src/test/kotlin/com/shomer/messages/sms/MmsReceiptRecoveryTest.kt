package com.shomer.messages.sms

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MmsReceiptRecoveryTest {
    @Test fun acceptsOnlyARequestedRetrievedInboxPduOnItsOriginalLine() {
        assertTrue(MmsReadReceipts.eligibleProviderRow(2, 2, 1, 132, 128, 100, "carrier-id"))
        assertFalse(MmsReadReceipts.eligibleProviderRow(2, 3, 1, 132, 128, 100, "carrier-id"))
        assertFalse(MmsReadReceipts.eligibleProviderRow(-1, -1, 1, 132, 128, 100, "carrier-id"))
        assertFalse(MmsReadReceipts.eligibleProviderRow(2, 2, 2, 132, 128, 100, "carrier-id"))
        assertFalse(MmsReadReceipts.eligibleProviderRow(2, 2, 1, 130, 128, 100, "carrier-id"))
        assertFalse(MmsReadReceipts.eligibleProviderRow(2, 2, 1, 132, 129, 100, "carrier-id"))
        assertFalse(MmsReadReceipts.eligibleProviderRow(2, 2, 1, 132, 128, 0, "carrier-id"))
        assertFalse(MmsReadReceipts.eligibleProviderRow(2, 2, 1, 132, 128, 100, "bad\nkey"))
    }

    @Test fun claimBindsIdentityAndOnlyConsumesAnUnclaimedReceiptRequest() {
        assertArrayEquals(arrayOf("7", "3", "100", "carrier-id"),
            MmsReadReceipts.Identity(7, 3, 100, "carrier-id").claimArgs())
        assertTrue(MmsReadReceipts.CLAIM_WHERE.contains("rr = 128"))
        assertTrue(MmsReadReceipts.CLAIM_WHERE.contains("msg_box = 1 AND m_type = 132"))
    }

    @Test fun restartingDoesNotReissueAnActiveDownloadOrLoseItsTimeout() {
        val now = 100_000L
        val started = MmsDownloadPolicy.claim(null, now, "token", true)
        assertEquals(MmsDownloadPolicy.TIMEOUT - 250, MmsDownloadPolicy.recoveryWait(started, now + 250, true))
        assertEquals(0L, MmsDownloadPolicy.recoveryWait(started, started.until + 50, true))
        assertEquals(MmsDownloadPolicy.TIMEOUT, MmsDownloadPolicy.recoveryWait(started, now - 1_000_000, true))
        // Switching off auto-download is no excuse to lose the active request's timeout.
        assertEquals(MmsDownloadPolicy.TIMEOUT, MmsDownloadPolicy.recoveryWait(started, now, false))
    }

    @Test fun exhaustedAndDisabledDownloadsCanBePresentedAsManual() {
        val now = 100_000L
        val failed = MmsDownloadPolicy.State(1, null, now + 1_000)
        assertEquals(1_000L, MmsDownloadPolicy.recoveryWait(failed, now, true))
        assertNull(MmsDownloadPolicy.recoveryWait(failed, now, false))
        assertNull(MmsDownloadPolicy.recoveryWait(failed.copy(count = MmsDownloadPolicy.MAX_AUTO), now, true))
        assertNull(MmsDownloadPolicy.recoveryWait(null, now, true))
    }
}
