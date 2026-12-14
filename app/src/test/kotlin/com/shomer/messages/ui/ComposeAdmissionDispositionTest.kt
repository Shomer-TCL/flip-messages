package com.shomer.messages.ui

import com.shomer.messages.ui.ComposeAdmissionJournal.*
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ComposeAdmissionDispositionTest {
    private val owner = Owner(Kind.DRAFT, 2)
    private val token = "a".repeat(32)
    private val editor = "b".repeat(32)
    private val part = "attachment_1.jpg"
    private class TestStore : Store {
        var entries = emptyList<Entry>()
        var failRelease = false
        override fun read() = entries
        override fun replace(entries: List<Entry>) {
            if (failRelease && entries.isEmpty()) error("journal unavailable")
            this.entries = entries
        }
    }

    @Test fun acceptedLeasePersistsUntilMatchingOwnerIsDurablyDisposed() {
        val store = TestStore()
        val journal = ComposeAdmissionJournal(store, Any())
        assertTrue(journal.prepare(Entry(owner, token, editor, listOf(part), destination = 55)) { true })
        assertTrue(journal.arm(owner, token))
        assertFalse(journal.accept(owner, token, Receipt(56, 2)))
        assertTrue(journal.accept(owner, token, Receipt(55, 2)))
        val current = (journal.lookup(owner, token) as Lookup.Found).entry
        val disposition = ComposeAdmissionDisposition(journal)
        assertFalse(disposition.settle(current, { false }) { fail("deleted before durable disposition") })
        assertFalse(journal.ifUnownedPart(part) { fail("unlink while accepted custody is active"); true })
        val steps = mutableListOf<String>()
        store.failRelease = true
        assertFalse(disposition.settle(current, { steps += "owner"; true }) { fail("ack failed") })
        store.failRelease = false
        assertTrue(disposition.settle(current, { steps += "owner"; true }) { name ->
            assertEquals(editor, name)
            assertEquals(Lookup.StaleCheckpoint, journal.lookup(owner, token))
            steps += "editor"
        })
        assertEquals(listOf("owner", "owner", "editor"), steps)
    }

    @Test fun neitherPreparedNorArmedCanDisposeOriginalOrUnlinkParts() {
        val journal = ComposeAdmissionJournal(TestStore(), Any())
        val initial = Entry(owner, token, editor, listOf(part), destination = 55)
        assertTrue(journal.prepare(initial) { true })
        val disposition = ComposeAdmissionDisposition(journal)
        assertFalse(disposition.settle(initial, { fail("pending"); true }) { fail("pending") })
        assertTrue(journal.arm(owner, token))
        assertFalse(disposition.settle(initial.copy(state = State.ARMED), { fail("unknown"); true }) { fail("unknown") })
        assertFalse(journal.ifUnownedPart(part) { fail("unknown"); true })
        assertEquals(55L, (journal.lookup(owner, token) as Lookup.Found).entry.destination)
    }

    @Test fun privateRejectionDoesNotThawWhenTheReplacementDraftCannotBeCommitted() {
        val journal = ComposeAdmissionJournal(TestStore(), Any())
        val privateOwner = Owner(Kind.EXTERNAL, checkpoint = "c".repeat(32))
        val entry = Entry(privateOwner, token, editor, listOf(part))
        assertTrue(journal.prepare(entry) { true })
        assertFalse(journal.ifEditableOwner(privateOwner) { fail("recreated origin wrote a second checkpoint"); true })
        assertTrue(journal.rejectUnarmed(privateOwner, token))
        val rejected = entry.copy(state = State.REJECTED)
        assertFalse(ComposeAdmissionDisposition(journal).settle(rejected, { false }) { fail("owner not transferred") })
        assertEquals(Lookup.Found(rejected), journal.lookup(privateOwner, token))
    }

    @Test fun inspectOnlyResolvesExactConversationAndDoesNotInvokeAnAdmissionOrReconciliation() {
        val compose = source("ui/ComposeActivity.kt")
        val inspect = compose.substringAfter("private fun inspectAdmissionChat")
            .substringBefore("private fun retirePrivateAdmissionOwner")
        assertTrue(inspect.contains("conversations().byId(id)"))
        assertTrue(inspect.contains("chat.hidden"))
        for (forbidden in listOf("submit(", "acknowledge(", "clearNewDraft(", "finish()"))
            assertFalse(forbidden, inspect.contains(forbidden))
        val transfer = compose.substringAfter("private suspend fun transferRejectedAdmission")
            .substringBefore("private fun thawTransferredDraft")
        assertTrue(transfer.indexOf("recoverRejectedComposeDraft") in
            0 until transfer.indexOf("retirePrivateAdmissionOwner"))
    }

    private fun source(relative: String): String {
        val path = "src/main/kotlin/com/shomer/messages/$relative"
        return File(path).takeIf { it.isFile }?.readText() ?: File("app", path).readText()
    }
}
