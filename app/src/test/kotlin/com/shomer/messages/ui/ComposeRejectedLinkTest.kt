package com.shomer.messages.ui

import com.shomer.messages.ui.ComposeAdmissionJournal.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ComposeRejectedLinkTest {
    private val old = Owner(Kind.FORWARD, checkpoint = "1".repeat(32), forwardOwner = "2".repeat(32))
    private val receipt = "3".repeat(32)
    private val state = ExternalShareSnapshot.State(
        ForwardHandoff.State("exact rejected input", listOf(Triple("/parts/a.jpg", "image/jpeg", "a.jpg")),
            listOf("555"), "", 1, 1, 4), emptySet(), finished = true, needsTarget = false)
    private val entry = Entry(old, receipt, "4".repeat(32), listOf("a.jpg"), destination = 42)

    private class Bytes : Store {
        var items: List<Entry> = emptyList()
        override fun read() = items
        override fun replace(entries: List<Entry>) { items = entries }
    }

    private fun encode(data: ExternalShareSnapshot.State, token: String = receipt) = ByteArrayOutputStream().let {
        ExternalShareSnapshot.encode(DataOutputStream(it), token, data); it.toByteArray()
    }

    private fun decode(data: ByteArray, token: String = receipt) =
        ExternalShareSnapshot.decode(DataInputStream(ByteArrayInputStream(data)), token)

    @Test fun linkedFormatPreservesEveryFieldAndExactForwardOwner() {
        val exact = state.copy(rejectedOwner = old)
        assertEquals(exact, decode(encode(exact)))
        assertNotEquals(old.copy(forwardOwner = "e".repeat(32)), decode(encode(exact)).rejectedOwner)
        assertTrue(runCatching { decode(encode(exact), "8".repeat(32)) }.isFailure)
        assertTrue(runCatching { encode(exact, old.checkpoint) }.isFailure)
        assertEquals(state, decode(encode(state)))
    }

    @Test fun missingOrMismatchedLinkCannotAcknowledgeOldRejectedCustody() {
        val bytes = Bytes()
        val journal = ComposeAdmissionJournal(bytes, Any())
        assertTrue(journal.prepare(entry) { true })
        assertTrue(journal.rejectUnarmed(old, receipt))
        val rejected = entry.copy(state = State.REJECTED)
        val disposition = ComposeAdmissionDisposition(journal)
        var replacement: ByteArray? = null
        fun exactLinked() = replacement?.let(::decode)?.let { it.rejectedOwner == old && it.editor == state.editor } == true
        assertFalse(disposition.settle(rejected, ::exactLinked) { fail("unreachable original") })
        assertEquals(Lookup.Found(rejected), journal.lookup(old, receipt))
        replacement = encode(state.copy(rejectedOwner = old.copy(forwardOwner = "9".repeat(32))))
        assertFalse(disposition.settle(rejected, ::exactLinked) { fail("wrong owner") })
        assertFalse(journal.ifUnownedPart("a.jpg") { fail("retained file"); true })
        replacement = encode(state.copy(rejectedOwner = old))
        assertEquals(Lookup.Found(rejected), journal.lookup(old, receipt)) // process loss before acknowledgment
        assertTrue(disposition.settle(rejected, ::exactLinked) { })
        assertEquals(Lookup.StaleCheckpoint, journal.lookup(old, receipt)) // old saved state follows the same token
        assertEquals(state.editor, decode(checkNotNull(replacement), receipt).editor)
    }

    @Test fun detachedCheckpointRetainsAttachmentAfterJournalRelease() {
        val bytes = Bytes()
        var detachedHolds = true
        val journal = ComposeAdmissionJournal(bytes, Any()) { part, unlink ->
            if (part == "a.jpg" && detachedHolds) false else unlink()
        }
        assertTrue(journal.prepare(entry) { true })
        assertTrue(journal.rejectUnarmed(old, receipt))
        assertTrue(journal.acknowledge(old, receipt))
        assertFalse(journal.ifUnownedPart("a.jpg") { fail("reachable detached owner"); true })
        detachedHolds = false
        assertTrue(journal.ifUnownedPart("a.jpg") { true })
    }

    @Test fun activityCanResumeALinkWithoutCallingAnyAdmissionAndSkipsRetiredForwardIntent() {
        val compose = source("ComposeActivity.kt")
        assertTrue(compose.contains("forwardToken = if (!detachedRegularDraft && !transferredAdmissionDraft"))
        val link = compose.substringAfter("private suspend fun thawRejectedAsDetached(")
            .substringBefore("private fun enterLinkedDetachedEditor(")
        assertTrue(link.contains("val nextSession = entry.token"))
        assertTrue(link.indexOf("establishRejectedLink(") in 0 until link.indexOf("ComposeAdmissionDisposition("))
        val recovery = compose.substringAfter("private fun restoreAdmission(")
            .substringBefore("private fun keepLegacyAdmissionDraft(")
        assertTrue(recovery.contains("followRejected(this, owner, token)"))
        assertTrue(recovery.contains("admissionJournal.lookup(newOwner)"))
        for (forbidden in listOf("startComposeAdmission(", "queueComposeAdmission(", "sendText("))
            assertFalse(forbidden, recovery.contains(forbidden))
        assertTrue(source("PrivateComposeAdmissionStore.kt").contains("ifNoLinkedReference("))
    }

    private fun source(name: String): String {
        val path = "src/main/kotlin/com/shomer/messages/ui/$name"
        return File(path).takeIf { it.isFile }?.readText() ?: File("app", path).readText()
    }
}
