package com.shomer.messages.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class NoteRestoreIdentityTest {
    private val first = NoteRestoreIdentity.PartHeader("same.jpg", "image/jpeg")
    private val second = NoteRestoreIdentity.PartHeader("second.jpg", "image/jpeg")
    private fun fingerprint(text: String): NoteRestoreIdentity.Fingerprint {
        val bytes = text.toByteArray()
        return checkNotNull(NoteRestoreIdentity.digest(ByteArrayInputStream(bytes), bytes.size.toLong()))
    }

    @Test fun filenamesAndBodyAloneNeverSuppressDifferentContentOrOrder() {
        val header = NoteRestoreIdentity.Header(42, "Keep both", null, listOf(first, second))
        val a = fingerprint("first")
        val b = fingerprint("other")
        val archived = NoteRestoreIdentity.Identity(header, listOf(a, b))
        val stock = NoteRestoreIdentity.Stock().apply { add(archived) }

        assertFalse(stock.take(NoteRestoreIdentity.Identity(header, listOf(b, b))))
        assertFalse(stock.take(NoteRestoreIdentity.Identity(header, listOf(b, a))))
        assertFalse(stock.take(archived.copy(header = header.copy(parts = listOf(second, first)))))
        assertFalse(stock.take(archived.copy(header = header.copy(deletedAt = 7))))
        assertFalse(stock.take(archived.copy(header = header.copy(parts = listOf(first.copy(mime = "image/png"), second)))))
        assertTrue(stock.take(archived))
        assertFalse(stock.take(archived))
    }

    @Test fun countedStockMaintainsMultiplicityForExactDuplicateNotes() {
        val identity = NoteRestoreIdentity.Identity(
            NoteRestoreIdentity.Header(8, "same text only", null, emptyList()), emptyList()
        )
        val stock = NoteRestoreIdentity.Stock().apply { add(identity); add(identity) }
        assertTrue(stock.take(identity))
        assertTrue(stock.take(identity))
        assertFalse(stock.take(identity))
    }

    @Test fun boundedDigestRequiresCompleteStreamAndVerifiesExactlyWhatWasCopied() {
        val content = "abc".toByteArray()
        val copy = ByteArrayOutputStream()
        val result = NoteRestoreIdentity.digest(ByteArrayInputStream(content), 3, copy)
        assertArrayEquals(content, copy.toByteArray())
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", result?.sha256)
        assertNull(NoteRestoreIdentity.digest(ByteArrayInputStream(content), 4))
        assertNull(NoteRestoreIdentity.digest(ByteArrayInputStream(content), 2))
        assertNull(NoteRestoreIdentity.digest(ByteArrayInputStream(content), 0))
        val unread = ByteArrayInputStream(content)
        assertNull(NoteRestoreIdentity.digest(unread, NoteRestoreIdentity.MAX_PART_BYTES + 1))
        assertEquals(3, unread.available())
    }

    @Test fun verificationDoesNotSwallowCancellation() {
        val cancellation = java.util.concurrent.CancellationException()
        try {
            NoteRestoreIdentity.digest(ByteArrayInputStream(byteArrayOf(1)), 1) { throw cancellation }
            fail("expected cancellation")
        } catch (actual: java.util.concurrent.CancellationException) {
            assertSame(cancellation, actual)
        }
    }
}
