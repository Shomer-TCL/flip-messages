package com.shomer.messages.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageNotificationKeysTest {
    @Test fun fullThreadIdsAndNotificationFamiliesCannotCollide() {
        val keys = listOf(
            MessageNotificationKeys.thread(1000),
            MessageNotificationKeys.thread(1001),
            MessageNotificationKeys.thread(1000L + (1L shl 32)),
            MessageNotificationKeys.summary,
            MessageNotificationKeys.role,
            MessageNotificationKeys.reminder(1000),
            MessageNotificationKeys.reminder(1000L + (1L shl 32))
        )
        assertEquals(keys.size, keys.toSet().size)
        assertEquals(setOf(1000, 1001), keys.map { it.id }.toSet())
    }

    @Test fun explicitlySeparateIncomingAlertCleanupFromOtherKinds() {
        assertTrue(MessageNotificationKeys.isIncoming(MessageNotificationKeys.thread(1001).tag))
        assertTrue(MessageNotificationKeys.isIncoming(MessageNotificationKeys.summary.tag))
        assertFalse(MessageNotificationKeys.isIncoming(MessageNotificationKeys.role.tag))
        assertFalse(MessageNotificationKeys.isIncoming(MessageNotificationKeys.reminder(1000).tag))
        assertFalse(MessageNotificationKeys.isIncoming(null))
    }
}
