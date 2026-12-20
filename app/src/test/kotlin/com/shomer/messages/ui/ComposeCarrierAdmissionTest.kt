package com.shomer.messages.ui

import com.shomer.messages.ui.ComposeAdmissionJournal.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ComposeCarrierAdmissionTest {
    private class StoreSwap : Store {
        val lock = Any()
        var entries: List<Entry> = emptyList()
        var rejectReceipt = false
        override fun read() = entries
        override fun replace(entries: List<Entry>) {
            if (rejectReceipt && entries.any { it.state == State.ACCEPTED }) throw IOException("disk full")
            this.entries = entries
        }
        fun journal() = ComposeAdmissionJournal(this, lock)
    }

    private val owner = Owner(Kind.DRAFT, 21)
    private val token = "0".repeat(31) + "1"
    private val editor = "0".repeat(31) + "2"

    @Test fun recreatedSmsOrMmsEditorCannotExecuteAnotherAdmission() = runBlocking {
        for (parts in listOf(emptyList(), listOf("attachment_1.jpg"))) {
            val store = StoreSwap()
            val journal = store.journal()
            assertTrue(journal.prepare(Entry(owner, token, editor, parts)) { true })
            val attempted = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            var writes = 0
            val old = async {
                ComposeCarrierAdmission(journal).submit(owner, token, 7) { evidence ->
                    evidence.started = true
                    attempted.complete(Unit)
                    finish.await()
                    writes++
                    evidence.acceptedId = 5
                    5L
                }
            }
            attempted.await()
            val replacement = ComposeCarrierAdmission(store.journal())
            assertEquals(ComposeCarrierAdmission.Outcome.Unknown, replacement.status(owner, token))
            assertEquals(ComposeCarrierAdmission.Outcome.Unknown,
                replacement.submit(owner, token, 7) { fail("duplicate queue entry"); null })
            for (part in parts)
                assertFalse(journal.ifUnownedPart(part) { fail("premature delete"); true })
            finish.complete(Unit)
            val accepted = ComposeCarrierAdmission.Outcome.Accepted(Receipt(7, 5))
            assertEquals(accepted, old.await())
            assertEquals(accepted, replacement.status(owner, token))
            assertEquals(1, writes)
        }
    }

    @Test fun platformExceptionAfterLocalRowStillReportsAcceptance() = runBlocking {
        val journal = StoreSwap().journal()
        assertTrue(journal.prepare(Entry(owner, token, editor, emptyList())) { true })
        val result = ComposeCarrierAdmission(journal).submit(owner, token, 7) { evidence ->
            evidence.started = true
            evidence.acceptedId = 5
            error("transport follow-up")
        }
        assertEquals(ComposeCarrierAdmission.Outcome.Accepted(Receipt(7, 5)), result)
    }

    @Test fun rejectedBeforeLocalWritePreservesCustodyAndIsDistinguishedFromUnknown() = runBlocking {
        val journal = StoreSwap().journal()
        assertTrue(journal.prepare(Entry(owner, token, editor, listOf("attachment.jpg"))) { true })
        assertEquals(ComposeCarrierAdmission.Outcome.Rejected,
            ComposeCarrierAdmission(journal).submit(owner, token, 7) { null })
        assertFalse(journal.ifUnownedPart("attachment.jpg") { fail("still owns draft"); true })
    }

    @Test fun lostReceiptRemainsUnknownEvenWhenQueueReturnedNormally() = runBlocking {
        val store = StoreSwap().apply { rejectReceipt = true }
        val journal = store.journal()
        assertTrue(journal.prepare(Entry(owner, token, editor, emptyList())) { true })
        val result = ComposeCarrierAdmission(journal).submit(owner, token, 7) { evidence ->
            evidence.started = true
            evidence.acceptedId = 5
            5L
        }
        assertEquals(ComposeCarrierAdmission.Outcome.Unknown, result)
        assertEquals(State.ARMED, (journal.lookup(owner, token) as Lookup.Found).entry.state)
    }

    @Test fun repoCarrierSeamArmsAtBothRealDurableWritesAndDoesNotUseForwardNoteAdoption() {
        val repo = source("data/Repo.kt")
        val carrier = repo.substringAfter("internal suspend fun queueComposeCarrier(")
            .substringBefore("suspend fun sendText(")
        assertTrue(carrier.contains("queueText("))
        assertTrue(carrier.contains("queueAttachment("))
        assertEquals(2, "carrierOnly = true".toRegex().findAll(carrier).count())
        val text = repo.substringAfter("private suspend fun queueText(").substringBefore("suspend fun sendAttachment(")
        val mms = repo.substringAfter("private suspend fun queueAttachment(").substringBefore("private val outgoingRecovery")
        for (segment in listOf(text, mms)) {
            val bail = segment.indexOf("if (carrierOnly")
            val arm = segment.indexOf("evidence?.started = true")
            val insert = segment.indexOf("db.messages().insert(msg)")
            val accept = segment.indexOf("evidence?.acceptedId = id")
            assertTrue("Carrier path must bail from Notes, arm before insert and acknowledge after insert",
                bail >= 0 && bail < arm && arm < insert && insert < accept)
        }
    }

    private fun source(relative: String): String {
        val path = "src/main/kotlin/com/shomer/messages/$relative"
        return File(path).takeIf { it.isFile }?.readText() ?: File("app", path).readText()
    }
}
