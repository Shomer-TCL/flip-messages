package com.shomer.messages.notify

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPrivacyTest {
    @Test fun hiddenOrBlockedChatMayNotPublishOrUseShadeActions() {
        assertFalse(NotificationPrivacy.eligible(hidden = true, notificationBlocked = false))
        assertFalse(NotificationPrivacy.eligible(hidden = false, notificationBlocked = true))
        assertFalse(NotificationPrivacy.eligible(hidden = true, notificationBlocked = true))
        assertTrue(NotificationPrivacy.eligible(hidden = false, notificationBlocked = false))
        assertFalse(NotificationPrivacy.eligible(hidden = false, notificationBlocked = false, filteredOut = true))
    }
}
