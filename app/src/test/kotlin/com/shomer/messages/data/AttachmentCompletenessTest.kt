package com.shomer.messages.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class AttachmentCompletenessTest {
    @Test fun exactBytesStayIdentical() {
        val input = ByteArray(22001) { it.toByte() }
        val out = ByteArrayOutputStream()
        assertTrue(AttachmentCompleteness.copyExact(ByteArrayInputStream(input), out, input.size.toLong()))
        assertArrayEquals(input, out.toByteArray())
    }

    @Test fun shortLongAndEmptySourcesCannotSucceed() {
        for ((bytes, expected) in listOf(ByteArray(7) to 8L, ByteArray(9) to 8L, ByteArray(0) to 0L)) {
            assertFalse(AttachmentCompleteness.copyExact(ByteArrayInputStream(bytes),
                ByteArrayOutputStream(), expected))
        }
    }

    @Test fun distinctAttachmentsWithTheSameDisplayNameRemainDistinctInArchive() {
        val a = AttachmentCompleteness.archiveEntry(14, "photo.jpg")
        val b = AttachmentCompleteness.archiveEntry(15, "photo.jpg")
        assertNotEquals(a, b)
        assertFalse(AttachmentCompleteness.archiveEntry(16, "../photo\\1.jpg").any { it == '/' || it == '\\' })
    }
}
