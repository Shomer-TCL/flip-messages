package com.shomer.messages.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Actual Room attempt ledger; a fake, isolated provider map only. No native
 * telephony resolver or carrier is touched by this instrumentation. */
class OutgoingCopyDeletionDeviceTest {
    @Test fun retainedRetryCopiesFenceParentCascadeUntilEveryVerifiedNativeCopyIsGone() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(app, AppDb::class.java).build()
        fun native(id: Long, date: String) = ProviderMessageIdentity.Snapshot(id, false,
            mapOf("date" to date, "date_sent" to null, "address" to "synthetic",
                "body" to "fixture", "type" to "2", "sub_id" to "1"))
        try {
            val chat = db.conversations().insert(ConversationEntity(convoKey = "copy-fixture", addresses = "copy-fixture"))
            val first = native(31, "100")
            val last = native(32, "101")
            val messageId = db.messages().insert(MessageEntity(convoId = chat, address = "synthetic",
                body = "fixture", date = 100, isMine = true, status = MsgStatus.SENT,
                telephonyId = last.id, providerFingerprint = last.fingerprint, deletedAt = 200))
            db.dispatches().put(OutgoingDispatch(messageId, "synthetic", "first", false, "N", ".",
                providerId = first.id, providerFingerprint = first.fingerprint))
            db.dispatches().put(OutgoingDispatch(messageId, "synthetic", "retry", false, "Y", ".",
                providerId = last.id, providerFingerprint = last.fingerprint))
            assertEquals(2, db.dispatches().forMessage(messageId).size)
            val rows = mutableMapOf(first.id to native(first.id, "999"), last.id to last)
            var failed = false
            val deletes = ArrayList<Long>()
            suspend fun attempt(): Boolean {
                val m = checkNotNull(db.messages().byId(messageId))
                val proofs = NativeCopyDeletion.proofs(m, db.dispatches().forMessage(messageId))
                val gone = NativeCopyDeletion.complete(proofs, true, read = { rows[it.id] },
                    delete = { snapshot ->
                        deletes += snapshot.id
                        if (failed && snapshot.id == first.id) false else rows.remove(snapshot.id) == snapshot
                    })
                if (gone) db.messages().hardDelete(messageId)
                return gone
            }
            assertFalse(attempt())
            assertTrue(deletes.isEmpty())
            assertEquals(2, db.dispatches().forMessage(messageId).size)
            rows[first.id] = first
            failed = true
            assertFalse(attempt())
            assertNotNull(db.messages().byId(messageId))
            assertEquals(2, db.dispatches().forMessage(messageId).size)
            assertFalse(rows.containsKey(last.id))
            failed = false
            assertTrue(attempt())
            assertNull(db.messages().byId(messageId))
            assertTrue(db.dispatches().forMessage(messageId).isEmpty())
            assertTrue(rows.isEmpty())
        } finally { db.close() }
    }
}
