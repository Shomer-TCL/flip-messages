package com.shomer.messages.data

import org.junit.Assert.*
import org.junit.Test

class RestoreMetadataPolicyTest {
    private val archive = RestoreMetadataPolicy.Archived(true, MsgStatus.DELIVERED, "123=2", "old result")
    private val sent = MessageEntity(convoId=1, address="123", body="message", date=1, isMine=true, status=MsgStatus.SENT)

    @Test fun interruptedUniqueMessageAddsMissingDeliveryButDoesNotRelockExistingAppRow() {
        val patch = RestoreMetadataPolicy.merge(sent, archive, appCreated=false, newNativeInsert=false)
        assertFalse(patch.lock)
        assertEquals(MsgStatus.DELIVERED, patch.status)
        assertEquals("123=2", patch.recipients)
        assertEquals("old result", patch.debug)
    }

    @Test fun matchingNewAppRowsRecoverLockAndDoNotRepresentANativeRetry() {
        val patch = RestoreMetadataPolicy.merge(sent, archive, appCreated=true, newNativeInsert=false)
        assertTrue(patch.lock)
        assertEquals(MsgStatus.DELIVERED, patch.status)
        assertNull(RestoreMetadataPolicy.merge(sent, archive.copy(status=MsgStatus.FAILED),
            appCreated=true, newNativeInsert=false).status)
    }

    @Test fun neverRewritesNewerDispatchFieldsOrBinnedMessages() {
        val live = sent.copy(dispatchToken="new", status=MsgStatus.READ_BY_RECIPIENT,
            recipientStatuses="123=7", deliveryDebug="new result")
        assertEquals(RestoreMetadataPolicy.Changes(false, null, null, null),
            RestoreMetadataPolicy.merge(live, archive, appCreated=false, newNativeInsert=false))
        assertEquals(RestoreMetadataPolicy.Changes(false, null, null, null),
            RestoreMetadataPolicy.merge(sent.copy(deletedAt=18), archive, appCreated=true, newNativeInsert=true))
    }

    @Test fun doesNotPromoteStateWhenOtherFreshMetadataAlreadyExists() {
        val patch = RestoreMetadataPolicy.merge(sent.copy(recipientStatuses="123=4"), archive,
            appCreated=false, newNativeInsert=false)
        assertNull(patch.status)
        assertNull(patch.recipients)
    }
    @Test fun olderReceiptDoesNotFillNewerStateWithOutdatedRecipientMetadata() {
        val patch = RestoreMetadataPolicy.merge(sent.copy(status=MsgStatus.READ_BY_RECIPIENT), archive,
            appCreated=false, newNativeInsert=false)
        assertEquals(RestoreMetadataPolicy.Changes(false, null, null, null), patch)
    }
}
