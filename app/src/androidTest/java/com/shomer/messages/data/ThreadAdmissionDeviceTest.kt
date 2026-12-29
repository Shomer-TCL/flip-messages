package com.shomer.messages.data

import android.os.Build
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import com.shomer.messages.ui.ForwardHandoff
import com.shomer.messages.ui.ThreadAdmission
import com.shomer.messages.ui.ComposeAdmissionJournal
import com.shomer.messages.ui.PrivateComposeAdmissionStore
import com.shomer.messages.util.Prefs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** The real thread admission controller, real durable private checkpoint and
 * draft pin, with only an in-memory Room writer. Never calls a carrier. */
class ThreadAdmissionDeviceTest {
    @Test fun localCommitRetiresExactlyOneDraftAndRejectsStaleEditor() = runBlocking {
        assertTrue("Synthetic admission fixture requires Android 11 emulator",
            Build.VERSION.SDK_INT == 30 && (Build.FINGERPRINT.contains("generic") ||
                Build.MODEL.contains("sdk_gphone", ignoreCase = true) ||
                Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDb::class.java).build()
        val fixture = Long.MAX_VALUE - 172L
        val prefs = Prefs.get(context)
        var writes = 0
        try {
            // A dedicated synthetic positive key is used only in preferences/journal.
            val chat = db.conversations().insert(ConversationEntity(convoKey = "thread-fixture", addresses = "thread-fixture"))
            val old = prefs.storedDraft(fixture)
            assertFalse(old.hasContent)
            val draft = old.copy(text = "synthetic thread body", start = 21, end = 21)
            assertTrue(prefs.saveThreadDraft(fixture, old, draft, durable = true))
            val controller = ThreadAdmission(context) { conversation, state, _, evidence ->
                assertEquals(fixture, conversation)
                assertEquals(draft.text, state.text)
                val id = db.withTransaction {
                    evidence.started = true
                    db.messages().insert(MessageEntity(convoId = chat, address = "synthetic", body = state.text,
                        date = 1, isMine = true, status = MsgStatus.SENDING))
                }
                writes++
                evidence.acceptedId = id
                id
            }
            val state = ForwardHandoff.State(draft.text, emptyList())
            val admitted = controller.submit(fixture, draft, draft, state, null)
            assertTrue(admitted.editable)
            assertEquals(draft.text, db.messages().byId(checkNotNull(admitted.acceptedId))?.body)
            assertEquals(MsgStatus.SENDING, db.messages().byId(checkNotNull(admitted.acceptedId))?.status)
            val retired = prefs.storedDraft(fixture)
            assertFalse(retired.hasContent)
            assertEquals(draft.generation + 1, retired.generation)
            // A stale editor carrying the old generation cannot pin or admit again.
            val stale = controller.submit(fixture, draft, draft, state, null)
            assertNull(stale.acceptedId)
            assertEquals(1, writes)
            assertEquals(retired, prefs.storedDraft(fixture))
            assertTrue(controller.recover(fixture).editable)
        } finally {
            db.close()
        }
    }

    @Test fun lostReceiptRemainsHeldAcrossReopenUntilExactFixtureEvidenceIsRecovered() = runBlocking {
        assertTrue("Synthetic admission fixture requires Android 11 emulator",
            Build.VERSION.SDK_INT == 30 && (Build.FINGERPRINT.contains("generic") ||
                Build.MODEL.contains("sdk_gphone", ignoreCase = true) ||
                Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = Long.MAX_VALUE - 173L
        val prefs = Prefs.get(context)
        val journal = PrivateComposeAdmissionStore.journal(context)
        val old = prefs.storedDraft(fixture)
        assertFalse(old.hasContent)
        val body = "synthetic receipt gap"
        val draft = old.copy(text = body, start = body.length, end = body.length)
        assertTrue(prefs.saveThreadDraft(fixture, old, draft, durable = true))
        var writes = 0
        val controller = ThreadAdmission(context) { _, _, _, evidence ->
            evidence.started = true
            writes++
            // Model interruption after durable admission but before the receipt.
            throw IllegalStateException("synthetic interrupted receipt")
        }
        val state = ForwardHandoff.State(body, emptyList())
        assertFalse(controller.submit(fixture, draft, draft, state, null).editable)
        val held = (journal.lookupThread(fixture) as ComposeAdmissionJournal.Lookup.Found).entry
        assertEquals(ComposeAdmissionJournal.State.ARMED, held.state)
        assertEquals(draft, prefs.storedDraft(fixture))
        val reopened = ThreadAdmission(context) { _, _, _, _ -> fail("No automatic readmission"); null }
        assertFalse(reopened.recover(fixture).editable)
        assertFalse(reopened.submit(fixture, draft, draft, state, null).editable)
        assertEquals(1, writes)
        // Fixture-only exact external proof clears test custody. Real recovery
        // never assumes this receipt or retransmits the ambiguous message.
        assertTrue(journal.accept(held.owner, held.token, ComposeAdmissionJournal.Receipt(fixture, 99L)))
        val settled = reopened.recover(fixture)
        assertTrue(settled.editable)
        assertEquals(99L, settled.acceptedId)
        assertFalse(prefs.storedDraft(fixture).hasContent)
    }

}
