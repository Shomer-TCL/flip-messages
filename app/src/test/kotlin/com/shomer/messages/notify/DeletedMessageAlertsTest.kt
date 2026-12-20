package com.shomer.messages.notify

import org.junit.Assert.*
import org.junit.Test

class DeletedMessageAlertsTest {
    @Test fun withdrawOnlyTheMatchingPreview() {
        val deleted = DeletedAlertContent(7, 91, wasVisible = true, reducedUnreadCount = true)
        assertTrue(IncomingAlertContent.Preview(7, 91, false).affectedByDeletion(deleted))
        assertFalse(IncomingAlertContent.Preview(7, 92, false).affectedByDeletion(deleted))
        assertFalse(IncomingAlertContent.Preview(8, 91, false).affectedByDeletion(deleted))
        assertFalse(IncomingAlertContent.Preview(8, 91, true).affectedByDeletion(deleted))
    }

    @Test fun formattedReactionMayContainAnOlderMessage() {
        val reaction = IncomingAlertContent.Preview(7, 92, related = true)
        assertTrue(reaction.affectedByDeletion(DeletedAlertContent(7, 91, true, false)))
        assertFalse(reaction.affectedByDeletion(DeletedAlertContent(7, 91, false, false)))
    }

    @Test fun aggregateAndLegacyAreHandledIndependently() {
        val deletedUnread = DeletedAlertContent(7, 91, true, true)
        val deletedRead = DeletedAlertContent(7, 91, true, false)
        val alreadyHidden = DeletedAlertContent(7, 91, false, false)
        assertTrue(IncomingAlertContent.Count.affectedByDeletion(deletedUnread))
        assertFalse(IncomingAlertContent.Count.affectedByDeletion(deletedRead))
        assertFalse(IncomingAlertContent.Count.affectedByDeletion(alreadyHidden))
        assertTrue(IncomingAlertContent.Legacy.affectedByDeletion(deletedRead))
        assertFalse(IncomingAlertContent.Legacy.affectedByDeletion(alreadyHidden))
    }
}
