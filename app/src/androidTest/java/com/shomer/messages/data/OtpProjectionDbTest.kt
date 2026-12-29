package com.shomer.messages.data

import androidx.room.Room
import androidx.room.withTransaction
import com.shomer.messages.ui.ThreadSnapshotReader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Real Room/SQLite checks on a synthetic, in-memory store. */
class OtpProjectionDbTest {
    @Test fun whitelistOnlyExposesTokenWithoutChangingBackingHistory() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(app, AppDb::class.java).build()
        try {
            val chat = db.conversations().insert(ConversationEntity(
                convoKey = "test-private", addresses = "test-private", filtered = true, walled = true,
                snippet = "private cached preview", draft = "private draft", unreadCount = 7, snippetDate = 99
            ))
            val token = "A7B912"
            val raw = "Your verification code for Example is ($token). Private remainder with order 987654."
            val extracted = checkNotNull(com.shomer.messages.util.VerificationCodes.extract(raw)).token
            assertEquals(token, extracted)
            val incoming = db.messages().insert(MessageEntity(
                convoId = chat, address = "test-private", body = raw, date = 10, isMine = false,
                read = false, status = MsgStatus.RECEIVED, isMms = true, filterPass = true,
                filterCode = extracted, deliveryDebug = "private diagnostic", mmsIncomplete = true
            ))
            val previous = db.messages().insert(MessageEntity(
                convoId = chat, address = "test-private", body = "Unrelated old incoming", date = 20,
                isMine = false, read = false, status = MsgStatus.RECEIVED
            ))
            val outgoing = db.messages().insert(MessageEntity(
                convoId = chat, address = "test-private", body = "Prior outgoing text", date = 30,
                isMine = true, status = MsgStatus.SENT
            ))
            val legacy = db.messages().insert(MessageEntity(
                convoId = chat, address = "test-private", body = "Old boolean-only pass", date = 40,
                isMine = false, status = MsgStatus.RECEIVED, filterPass = true
            ))
            val part = db.parts().insert(PartEntity(
                messageId = incoming, mimeType = "image/test", filePath = "/synthetic/private", fileName = "private"
            ))
            db.elements().insertAll(listOf(ElementEntity(messageId = incoming, type = ElementType.URL,
                value = "https://private.invalid")))
            assertEquals(listOf(incoming), db.messages().latest(chat, 20).map { it.id })
            assertNull(db.messages().visibleById(chat, previous))
            assertNull(db.messages().visibleById(chat, outgoing))
            assertNull(db.messages().visibleById(chat, legacy))
            val visible = checkNotNull(db.messages().visibleById(chat, incoming))
            assertEquals(token, visible.body)
            assertEquals(token, visible.filterCode)
            assertFalse(visible.isMms)
            assertFalse(visible.mmsIncomplete)
            assertEquals("", visible.deliveryDebug)
            assertEquals(raw, db.messages().byId(incoming)?.body)
            assertEquals(token, db.messages().newestPass(chat)?.body)
            assertEquals(token, db.messages().newest(chat)?.body)
            assertEquals(legacy, db.messages().newestRaw(chat)?.id)
            assertNull(db.parts().visiblePart(chat, part))
            assertTrue(db.parts().visibleByMessages(listOf(incoming)).isEmpty())
            assertTrue(db.elements().visibleByMessages(listOf(incoming)).isEmpty())
            val summary = db.conversations().visible().single()
            assertEquals(token, summary.snippet)
            assertEquals("", summary.draft)
            assertEquals(10L, summary.snippetDate)
            assertEquals(1, summary.unreadCount)
            assertTrue(db.messages().search("\"Private*\"").isEmpty())
            assertTrue(db.messages().searchCodes("Private").isEmpty())
            assertEquals(token, db.messages().searchCodes("A7B").single().body)
            db.messages().clearPasses()
            assertTrue(db.conversations().visible().isEmpty())
            assertTrue(db.messages().latest(chat, 20).isEmpty())
            assertTrue(db.messages().searchCodes("A7B").isEmpty())
            assertEquals(raw, db.messages().byId(incoming)?.body)
            db.conversations().setFiltered(chat, false, false)
            assertEquals(4, db.messages().latest(chat, 20).size)
            assertEquals(raw, db.messages().visibleById(chat, incoming)?.body)
            assertEquals(part, db.parts().visiblePart(chat, part)?.id)
            assertEquals(1, db.elements().visibleByMessages(listOf(incoming)).size)
        } finally { db.close() }
    }
    @Test fun openThreadSnapshotDoesNotWaitForStorageOwnerAndLiveTailCanAdvance() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(app, AppDb::class.java).build()
        try {
            val chatId = db.conversations().insert(ConversationEntity(convoKey = "synthetic", addresses = "5550101"))
            val chat = checkNotNull(db.conversations().byId(chatId))
            val existing = db.messages().insert(MessageEntity(convoId = chatId, address = "5550101",
                body = "Synthetic first", date = 10, isMine = false, status = MsgStatus.RECEIVED, isMms = true))
            db.parts().insert(PartEntity(messageId = existing, mimeType = "image/test",
                filePath = "/synthetic/missing-copy", fileName = "synthetic.jpg", size = 4))
            // Model the actual lock order of MMS ingest: admitted storage owner
            // is waiting for a Room write. The production thread reader must
            // finish its Room snapshot without trying to obtain that storage lock.
            val storage = Mutex()
            val storageOwned = CompletableDeferred<Unit>()
            val readEntered = CompletableDeferred<Unit>()
            val writer = async(Dispatchers.IO) {
                storage.withLock {
                    storageOwned.complete(Unit)
                    readEntered.await()
                    db.withTransaction {
                        db.messages().insert(MessageEntity(convoId = chatId, address = "5550101",
                            body = "Synthetic second", date = 20, isMine = false, status = MsgStatus.RECEIVED))
                    }
                }
            }
            withTimeout(5000) { storageOwned.await() }
            val first = withTimeout(5000) {
                db.withTransaction {
                    readEntered.complete(Unit)
                    ThreadSnapshotReader.read(db, chat, db.messages().latest(chatId, 60).reversed())
                }
            }
            assertEquals(listOf(existing), first.map { it.msg.id })
            assertEquals("Synthetic first", first.single().msg.body)
            assertEquals("synthetic.jpg", first.single().parts.single().fileName)
            val accepted = withTimeout(5000) { writer.await() }
            val after = db.withTransaction {
                ThreadSnapshotReader.read(db, chat, db.messages().newerThan(chatId, 10, existing, 60))
            }
            assertEquals(listOf(accepted), after.map { it.msg.id })
            assertEquals("Synthetic second", after.single().msg.body)
        } finally { db.close() }
    }
}
