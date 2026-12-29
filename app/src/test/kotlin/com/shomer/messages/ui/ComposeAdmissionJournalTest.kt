package com.shomer.messages.ui

import com.shomer.messages.ui.ComposeAdmissionJournal.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ComposeAdmissionJournalTest {
    private fun ComposeAdmissionJournal.prepare(entry: Entry): Boolean = prepare(entry) { true }

    private class Bytes : Store {
        var bytes: ByteArray? = null
        var failBeforeWrite = false
        var failAfterWrite = false
        val lock = Any()

        override fun read() = bytes?.let { decode(DataInputStream(ByteArrayInputStream(it))) }.orEmpty()

        override fun replace(entries: List<Entry>) {
            if (failBeforeWrite) throw IOException()
            bytes = ByteArrayOutputStream().also { encode(DataOutputStream(it), entries) }.toByteArray()
            if (failAfterWrite) throw IOException()
        }

        private fun encode(out: DataOutputStream, entries: List<Entry>) = ComposeAdmissionJournal.encode(out, entries)
        private fun decode(input: DataInputStream) = ComposeAdmissionJournal.decode(input)
        fun open() = ComposeAdmissionJournal(this, lock)
    }

    private fun token(value: Int) = value.toString(16).padStart(32, '0')
    private val entry = Entry(Owner(Kind.DRAFT, generation = 9), token(1), token(2), listOf("attachment_2.m4a"))
    private val receipt = Receipt(conversation = 42, message = 43)

    @Test fun threadOwnerSurvivesGenerationAdvanceAndIsIndependentOfOtherChats() {
        val bytes = Bytes()
        val journal = bytes.open()
        val thread = entry.copy(owner = Owner(Kind.THREAD, 9, "42"), destination = 42)
        assertTrue(journal.prepare(thread))
        val newer = thread.copy(owner = Owner(Kind.THREAD, 10, "42"), token = token(3), editor = token(4))
        assertFalse(journal.prepare(newer))
        val other = newer.copy(owner = Owner(Kind.THREAD, 10, "44"), destination = 44)
        assertTrue(journal.prepare(other))
        assertTrue(journal.arm(thread.owner, thread.token))
        assertFalse(journal.rejectUnarmed(thread.owner, thread.token))
        assertFalse(journal.accept(thread.owner, thread.token, Receipt(44, 43)))
        assertTrue(journal.accept(thread.owner, thread.token, receipt))
        assertEquals(Lookup.Found(thread.copy(state = State.ACCEPTED, receipt = receipt)), bytes.open().lookupThread(42))
        assertEquals(Lookup.Found(other), bytes.open().lookupThread(44))
        assertTrue(journal.acknowledge(thread.owner, thread.token))
        assertEquals(Lookup.Editable, journal.lookupThread(42))
        assertFalse(journal.prepare(newer.copy(destination = 44)))
    }

    @Test fun recreationAndFreshDraftOpenAreBothFencedByOneDurableOwner() {
        val bytes = Bytes()
        val old = bytes.open()
        assertTrue(old.prepare(entry))
        val replacement = bytes.open()
        assertEquals(Lookup.Found(entry), replacement.lookup(entry.owner, entry.token))
        assertEquals(Lookup.Found(entry), replacement.lookup(entry.owner))
        assertFalse(replacement.prepare(entry.copy(token = token(3), editor = token(4))))
        assertTrue(old.arm(entry.owner, entry.token))
        assertFalse(replacement.arm(entry.owner, entry.token))
        assertFalse(replacement.rejectUnarmed(entry.owner, entry.token))
        assertEquals(Lookup.Found(entry.copy(state = State.ARMED)), bytes.open().lookup(entry.owner))
    }

    @Test fun acceptedCannotDowngradeAndStaleSavedTokenCannotReopenAfterAcknowledgment() {
        val bytes = Bytes()
        val journal = bytes.open()
        assertTrue(journal.prepare(entry))
        assertTrue(journal.arm(entry.owner, entry.token))
        assertFalse(journal.accept(entry.owner, entry.token, Receipt(0, 43)))
        assertTrue(journal.accept(entry.owner, entry.token, receipt))
        val recovered = bytes.open()
        assertEquals(Lookup.Found(entry.copy(state = State.ACCEPTED, receipt = receipt)),
            recovered.lookup(entry.owner, entry.token))
        assertFalse(recovered.rejectUnarmed(entry.owner, entry.token))
        assertFalse(recovered.accept(entry.owner, entry.token, Receipt(44, 45)))
        assertFalse(recovered.acknowledge(entry.owner, token(90)))
        assertTrue(recovered.acknowledge(entry.owner, entry.token))
        assertEquals(Lookup.StaleCheckpoint, recovered.lookup(entry.owner, entry.token))
        assertEquals(Lookup.Editable, recovered.lookup(entry.owner, null))
    }

    @Test fun onlyDefinitelyUnarmedMayReleaseRejectedOwnership() {
        val journal = Bytes().open()
        assertTrue(journal.prepare(entry))
        assertFalse(journal.acknowledge(entry.owner, entry.token))
        assertTrue(journal.rejectUnarmed(entry.owner, entry.token))
        assertTrue(journal.acknowledge(entry.owner, entry.token))
        assertTrue(journal.prepare(entry.copy(token = token(3), editor = token(4))))
        assertEquals(Lookup.StaleCheckpoint, journal.lookup(entry.owner, entry.token))
    }

    @Test fun failedArmNeverGrantsAuthorityEvenIfWriteLanded() {
        val bytes = Bytes()
        val journal = bytes.open()
        assertTrue(journal.prepare(entry))
        bytes.failBeforeWrite = true
        assertFalse(journal.arm(entry.owner, entry.token))
        assertEquals(Lookup.Found(entry), journal.lookup(entry.owner))
        bytes.failBeforeWrite = false
        bytes.failAfterWrite = true
        assertFalse(journal.arm(entry.owner, entry.token))
        assertEquals(Lookup.Found(entry.copy(state = State.ARMED)), bytes.open().lookup(entry.owner))
        assertFalse(journal.acknowledge(entry.owner, entry.token))
    }

    @Test fun acceptanceWriteFailureDoesNotTurnUncertainIntoEditable() {
        val bytes = Bytes()
        val journal = bytes.open()
        assertTrue(journal.prepare(entry))
        assertTrue(journal.arm(entry.owner, entry.token))
        bytes.failBeforeWrite = true
        assertFalse(journal.accept(entry.owner, entry.token, receipt))
        assertEquals(Lookup.Found(entry.copy(state = State.ARMED)), bytes.open().lookup(entry.owner))
        assertFalse(journal.acknowledge(entry.owner, entry.token))
    }

    @Test fun attachmentDeletionIsFencedUntilExplicitReconciliation() {
        val journal = Bytes().open()
        assertTrue(journal.prepare(entry))
        var removed = 0
        fun remove() = journal.ifUnownedPart(entry.parts.single()) { removed++; true }
        assertFalse(remove())
        assertTrue(journal.arm(entry.owner, entry.token))
        assertFalse(remove())
        assertTrue(journal.accept(entry.owner, entry.token, receipt))
        assertFalse(remove())
        assertTrue(journal.acknowledge(entry.owner, entry.token))
        assertTrue(remove())
        assertEquals(1, removed)
    }

    @Test fun custodyMustBeVerifiedAtTheClaimBoundary() {
        val journal = Bytes().open()
        var exists = true
        assertTrue(journal.ifUnownedPart(entry.parts.single()) { exists = false; true })
        assertFalse(journal.prepare(entry) { exists })
        assertEquals(Lookup.Editable, journal.lookup(entry.owner))
        exists = true
        assertTrue(journal.prepare(entry) { exists })
        assertFalse(journal.ifUnownedPart(entry.parts.single()) { exists = false; true })
        assertTrue(exists)
    }

    @Test fun invalidOrCorruptStorageFailsClosed() {
        val bytes = Bytes()
        val journal = bytes.open()
        assertFalse(journal.prepare(entry.copy(parts = listOf("../file"))))
        assertFalse(journal.prepare(entry.copy(parts = listOf("attachment", "attachment"))))
        bytes.bytes = byteArrayOf(0)
        assertEquals(Lookup.Unavailable, journal.lookup(entry.owner))
        assertFalse(journal.prepare(entry))
        assertFalse(journal.ifUnownedPart(entry.parts.single()) { fail("must not unlink"); true })
    }

    @Test fun capacityDoesNotEvictUnresolvedEntries() {
        val journal = Bytes().open()
        for (i in 0 until ComposeAdmissionJournal.MAX_ENTRIES) {
            assertTrue(journal.prepare(entry.copy(owner = Owner(Kind.DRAFT, i.toLong()),
                token = token(100 + i), editor = token(200 + i))))
        }
        assertFalse(journal.prepare(entry.copy(owner = Owner(Kind.DRAFT, 99))))
        assertEquals(State.PREPARED, (journal.lookup(Owner(Kind.DRAFT, 0)) as Lookup.Found).entry.state)
    }

    @Test fun privateKindsHaveSeparateOpaqueOwnerNamespaces() {
        val journal = Bytes().open()
        val external = entry.copy(owner = Owner(Kind.EXTERNAL, checkpoint = token(50)))
        val forward = entry.copy(owner = Owner(Kind.FORWARD, checkpoint = token(50), forwardOwner = token(60)),
            token = token(3), editor = token(4))
        assertTrue(journal.prepare(external))
        assertTrue(journal.prepare(forward))
        assertEquals(Lookup.StaleCheckpoint, journal.lookup(forward.owner, external.token))
        assertEquals(Lookup.Found(forward), journal.lookup(forward.owner, forward.token))
    }
}
