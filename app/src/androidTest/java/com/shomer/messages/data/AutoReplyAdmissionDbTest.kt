package com.shomer.messages.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AutoReplyAdmissionDbTest {
    @Test fun pendingSchedulesDoNotVetoLiveArrivalButRealTrafficDoes() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(app, AppDb::class.java).build()
        try {
            val chat = db.conversations().insert(ConversationEntity(
                convoKey = "synthetic-blocked", addresses = "synthetic-blocked", filtered = true, walled = true
            ))
            suspend fun put(date: Long, mine: Boolean, status: Int, scheduled: Long? = null,
                            deleted: Long? = null, keyword: Boolean = false) = db.messages().insert(MessageEntity(
                convoId = chat, address = "synthetic-blocked", body = "synthetic", date = date,
                isMine = mine, status = status, scheduledAt = scheduled, deletedAt = deleted,
                blockedByKeyword = keyword
            ))
            val latestIncoming = put(100, false, MsgStatus.RECEIVED)
            val future = put(1000, true, MsgStatus.SCHEDULED, 1000)
            put(1001, true, MsgStatus.SCHEDULE_MISSED, 1001)
            val future2 = put(1002, true, MsgStatus.SCHEDULE_ALARM_FAILED, 1002)
            assertEquals(future2, db.messages().newestRaw(chat)?.id)
            assertEquals(latestIncoming, db.messages().newestForAutoReply(chat)?.id)
            assertFalse(db.messages().hasOutboundAfter(chat, chat, latestIncoming, 100))
            put(1100, true, MsgStatus.CANCELED)
            put(1101, true, MsgStatus.SEND_INTERRUPTED)
            put(1102, false, MsgStatus.RECEIVED, deleted = 1103)
            put(1103, false, MsgStatus.RECEIVED, keyword = true)
            assertEquals(latestIncoming, db.messages().newestForAutoReply(chat)?.id)
            val newIncoming = put(200, false, MsgStatus.RECEIVED)
            assertEquals(newIncoming, db.messages().newestForAutoReply(chat)?.id)
            val outgoing = put(300, true, MsgStatus.SENT)
            assertEquals(outgoing, db.messages().newestForAutoReply(chat)?.id)
            assertTrue(db.messages().hasOutboundAfter(chat, chat, newIncoming, 200))
            // Handoff may see exactly its own inserted row, but not an
            // unrelated manual send or newer incoming row.
            assertFalse(db.messages().hasOutboundAfterExcept(chat, chat, newIncoming, 200, outgoing))
            val manual = put(400, true, MsgStatus.SENDING)
            assertEquals(manual, db.messages().newestForAutoReply(chat)?.id)
            assertTrue(db.messages().hasOutboundAfterExcept(chat, chat, newIncoming, 200, outgoing))
            assertNotNull(db.messages().byId(future))
        } finally { db.close() }
    }
}
