package com.shomer.messages.data

import org.junit.Assert.*
import org.junit.Test

class RestoreSchedulePolicyTest {
    @Test fun bothOverdueAndFutureSchedulesComeBackWithoutAnAlarmOrProviderRow() {
        for (time in listOf(1L, Long.MAX_VALUE)) {
            val original = MessageEntity(
                id = 99, convoId = 3, address = "+15550000100", body = "Hello",
                date = time, isMine = true, status = MsgStatus.SCHEDULED,
                scheduledAt = time, telephonyId = 64, recipientStatuses = "obsolete"
            )
            assertTrue(RestoreSchedulePolicy.keepsLocal(original.status, original.scheduledAt))
            val archived = RestoreSchedulePolicy.paused(original, 42)
            assertEquals(MsgStatus.CANCELED, archived.status)
            assertNull(archived.scheduledAt)
            assertNull(archived.telephonyId)
            assertTrue(archived.recipientStatuses.isEmpty())
            assertEquals(0L, archived.id)
            assertEquals(42L, archived.convoId)
            assertEquals(original.address, archived.address)
            assertEquals(original.body, archived.body)
        }
    }

    @Test fun unfinishedAttemptsStayLocalButHistoryRemainsImportable() {
        listOf(MsgStatus.SCHEDULED, MsgStatus.CANCELED, MsgStatus.RETRYING,
            MsgStatus.SENDING, MsgStatus.COMPRESSING).forEach {
            assertTrue(RestoreSchedulePolicy.keepsLocal(it, null))
        }
        listOf(MsgStatus.SENT, MsgStatus.RECEIVED, MsgStatus.DELIVERED).forEach {
            assertFalse(RestoreSchedulePolicy.keepsLocal(it, null))
        }
    }
}
