package com.shomer.messages.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DispatchPolicyTest {
    @Test fun processRestartFailsOnlyDefinitelyUnsubmittedAttempts() {
        val (prepared, state) = DispatchPolicy.recoverPending("...", DispatchPolicy.PREPARED)
        assertEquals("NNN", prepared)
        assertEquals(MsgStatus.FAILED, DispatchPolicy.dispatchStatus(prepared, "...", state))
        val (submitted, unknown) = DispatchPolicy.recoverPending(".Y", DispatchPolicy.HANDOFF_STARTED)
        assertEquals(".Y", submitted)
        assertEquals(DispatchPolicy.CONFIRMATION_UNKNOWN, unknown)
        assertEquals(MsgStatus.SEND_UNCONFIRMED, DispatchPolicy.dispatchStatus(submitted, "..", unknown))
        assertEquals(MsgStatus.SEND_UNCONFIRMED,
            DispatchPolicy.aggregate(listOf(MsgStatus.SEND_UNCONFIRMED, MsgStatus.FAILED)))
        assertEquals(MsgStatus.SENT, DispatchPolicy.dispatchStatus(
            DispatchPolicy.part(submitted, 0, true), "..", unknown))
        assertEquals("YY" to DispatchPolicy.HANDOFF_STARTED,
            DispatchPolicy.recoverPending("YY", DispatchPolicy.HANDOFF_STARTED))
    }


    @Test fun lastPartFirstCannotMarkMultipartSent() {
        val thirdOnly = DispatchPolicy.part(DispatchPolicy.pending(3), 2, true)
        assertEquals(MsgStatus.SENDING, DispatchPolicy.dispatchStatus(thirdOnly, "..."))
        val failedFirst = DispatchPolicy.part(thirdOnly, 0, false)
        val complete = DispatchPolicy.part(failedFirst, 1, true)
        assertEquals(MsgStatus.SEND_UNCONFIRMED, DispatchPolicy.dispatchStatus(complete, "..."))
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

    @Test fun aMissingCallbackTimesOutOnlyAnAlreadyHandedOffActiveAttempt() {
        val started = DispatchPolicy.HANDOFF_STARTED
        val prepared = DispatchPolicy.PREPARED
        val timedOut = DispatchPolicy.afterCallbackTimeout("Y.", started)
        assertEquals(DispatchPolicy.CONFIRMATION_UNKNOWN, timedOut)
        assertEquals(MsgStatus.SEND_UNCONFIRMED, DispatchPolicy.dispatchStatus("Y.", "..", timedOut))
        assertEquals(started, DispatchPolicy.afterCallbackTimeout("YY", started))
        assertEquals(prepared, DispatchPolicy.afterCallbackTimeout("..", prepared))
        assertEquals(MsgStatus.SENT, DispatchPolicy.dispatchStatus(
            DispatchPolicy.part("Y.", 1, true), "..", timedOut))
    }

    @Test fun transportRulesCoverEmailLongSmsAndGroups() {
        assertTrue(DispatchPolicy.wantsMms(listOf("a@example.com"), 1, 4, false))
        assertTrue(DispatchPolicy.wantsMms(listOf("+12025550001"), 5, 4, false))
        assertTrue(DispatchPolicy.wantsMms(listOf("123", "456"), 1, 4, true))
        assertFalse(DispatchPolicy.wantsMms(listOf("123", "456"), 4, 4, false))
    }
    @Test fun oldDeliveryEvidenceDoesNotOverwriteClaimBeforeBeginDispatch() {
        assertFalse(DispatchPolicy.canProjectCallback("", MsgStatus.SENDING))
        assertFalse(DispatchPolicy.canProjectCallback("older", MsgStatus.CANCELED))
        assertFalse(DispatchPolicy.canProjectCallback("", MsgStatus.SEND_INTERRUPTED))
        assertTrue(DispatchPolicy.canProjectCallback("newer", MsgStatus.SENDING))
        assertEquals(MsgStatus.RETRYING, DispatchPolicy.nextQueueStatus(MsgStatus.RETRYING, MsgStatus.FAILED))
        assertEquals(MsgStatus.DELIVERED, DispatchPolicy.nextQueueStatus(MsgStatus.RETRYING, MsgStatus.DELIVERED))
    }

    @Test fun successfulRecipientFromPreviousRetryIsNotSelectedAgain() {
        val oldFailure = DispatchPolicy.TargetState("a", "old", MsgStatus.FAILED)
        val priorDelivery = DispatchPolicy.TargetState("a", "prior", MsgStatus.DELIVERED)
        val activeSending = DispatchPolicy.TargetState("b", "current", MsgStatus.SENDING)
        val oldBSend = DispatchPolicy.TargetState("b", "prior", MsgStatus.SENT)
        val rows = listOf(oldFailure, priorDelivery, activeSending, oldBSend)
        val expected = mapOf("a" to MsgStatus.DELIVERED, "b" to MsgStatus.SENDING)
        assertEquals(expected, DispatchPolicy.targetStates("current", rows))
        assertEquals(expected, DispatchPolicy.targetStates("current", rows.reversed()))
        assertEquals(MsgStatus.SENDING, DispatchPolicy.aggregate(expected.values))
        val settled = DispatchPolicy.targetStates("current",
            rows - activeSending + activeSending.copy(status = MsgStatus.FAILED))
        assertEquals(mapOf("a" to MsgStatus.DELIVERED, "b" to MsgStatus.SENT), settled)
    }

}
