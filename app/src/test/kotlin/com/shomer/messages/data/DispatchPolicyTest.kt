package com.shomer.messages.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DispatchPolicyTest {
    @Test fun lastPartFirstCannotMarkMultipartSent() {
        val thirdOnly = DispatchPolicy.part(DispatchPolicy.pending(3), 2, true)
        assertEquals(MsgStatus.SENDING, DispatchPolicy.dispatchStatus(thirdOnly, "..."))
        val failedFirst = DispatchPolicy.part(thirdOnly, 0, false)
        val complete = DispatchPolicy.part(failedFirst, 1, true)
        assertEquals(MsgStatus.FAILED, DispatchPolicy.dispatchStatus(complete, "..."))
        assertEquals(complete, DispatchPolicy.part(complete, 0, true))
        assertEquals(complete, DispatchPolicy.part(complete, 300, true))
    }

    @Test fun allPartsMustBeDeliveredAndTemporaryReportsDoNotBlockSuccess() {
        val firstDelivered = DispatchPolicy.deliveryPart("..", 0, true)
        assertEquals(firstDelivered, DispatchPolicy.deliveryPart(firstDelivered, 1, false))
        assertEquals(MsgStatus.SENT, DispatchPolicy.dispatchStatus("YY", firstDelivered))
        val allDelivered = DispatchPolicy.deliveryPart(firstDelivered, 1, true)
        assertEquals(MsgStatus.DELIVERED, DispatchPolicy.dispatchStatus("YY", allDelivered))
    }

    @Test fun recipientFailureDoesNotAllowRetryWhileOtherRecipientsStillSending() {
        assertEquals(MsgStatus.SENDING, DispatchPolicy.aggregate(listOf(MsgStatus.FAILED, MsgStatus.SENDING)))
        assertEquals(MsgStatus.FAILED, DispatchPolicy.aggregate(listOf(MsgStatus.DELIVERED, MsgStatus.FAILED)))
        assertEquals(MsgStatus.DELIVERED, DispatchPolicy.aggregate(listOf(MsgStatus.DELIVERED, MsgStatus.READ_BY_RECIPIENT)))
    }

    @Test fun transportRulesCoverEmailLongSmsAndGroups() {
        assertTrue(DispatchPolicy.wantsMms(listOf("a@example.com"), 1, 4, false))
        assertTrue(DispatchPolicy.wantsMms(listOf("+12025550001"), 5, 4, false))
        assertTrue(DispatchPolicy.wantsMms(listOf("123", "456"), 1, 4, true))
        assertFalse(DispatchPolicy.wantsMms(listOf("123", "456"), 4, 4, false))
    }
}
