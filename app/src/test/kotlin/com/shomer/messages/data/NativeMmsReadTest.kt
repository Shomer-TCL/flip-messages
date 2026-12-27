package com.shomer.messages.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import org.junit.Assert.*
import org.junit.Test

class NativeMmsReadTest {
    private fun bytes(vararg contents: Int) = ByteArrayInputStream(contents.map { it.toByte() }.toByteArray())
    private fun copy(input: InputStream, size: Long, cap: Long = 10) =
        NativeMmsRead.copy(input, ByteArrayOutputStream(), size, cap)

    @Test fun onlyAuthenticatedNewNoticeModesCanWakeArchive() {
        for (manual in listOf(false, true)) {
            val recovered = NativeMmsRead.noticeMode(manual, newArrival = false)
            val live = NativeMmsRead.noticeMode(manual, newArrival = true)
            assertFalse(NativeMmsRead.newArrivalNotice(recovered))
            assertTrue(NativeMmsRead.newArrivalNotice(live))
            assertEquals(manual, NativeMmsRead.manualNotice(recovered))
            assertEquals(manual, NativeMmsRead.manualNotice(live))
        }
        assertFalse(NativeMmsRead.newArrivalNotice(0))
        assertFalse(NativeMmsRead.newArrivalNotice(99))
    }

    @Test fun requiresExactStreamBeforePublishing() {
        assertTrue(copy(bytes(1, 2), 2))
        assertFalse(copy(bytes(1), 2))
        assertFalse(copy(bytes(1, 2, 3), 2))
        assertFalse(copy(bytes(), 0))
        assertFalse(copy(bytes(1), -1))
        assertFalse(copy(object : InputStream() {
            override fun read() = 1
            override fun read(b: ByteArray, off: Int, len: Int) = 0
        }, 2))
    }

    @Test fun rejectsBeforeReadingBeyondBudget() {
        val unreadable = object : InputStream() { override fun read(): Int = error("must not read") }
        assertFalse(copy(unreadable, 11))
        assertFalse(copy(unreadable, NativeMmsRead.MAX_BYTES + 1, Long.MAX_VALUE))
    }

    @Test fun detectsEqualLengthChangedBytes() {
        assertTrue(NativeMmsRead.sameBytes(bytes(1, 2), bytes(1, 2), 2))
        assertFalse(NativeMmsRead.sameBytes(bytes(1, 2), bytes(2, 1), 2))
    }

    @Test fun verifiesUniqueManifestAndExpectedCount() {
        val seen = HashSet<Long>()
        assertTrue(NativeMmsRead.acceptPart(42, 0, seen))
        assertFalse(NativeMmsRead.acceptPart(42, 1, seen))
        assertFalse(NativeMmsRead.acceptPart(0, 1, seen))
        assertFalse(NativeMmsRead.acceptPart(43, NativeMmsRead.MAX_PARTS, seen))
        assertFalse(NativeMmsRead.matchesPduCount(3, 2))
        assertFalse(NativeMmsRead.matchesPduCount(3, 4))
        assertTrue(NativeMmsRead.matchesPduCount(3, 3))
    }

    @Test fun inlineHtmlIsBodyTextButVcardsStillRequireFileAdmission() {
        assertTrue(NativeMmsRead.isBodyText("text/plain"))
        assertTrue(NativeMmsRead.isBodyText("text/html"))
        assertFalse(NativeMmsRead.isBodyText("text/vcard"))
    }

    @Test fun distinguishesEmptyManifestFromKnownSubjectOnlyMessage() {
        assertFalse(NativeMmsRead.hasPayload(listOf("application/smil"), "Caption", 10L))
        assertFalse(NativeMmsRead.hasPayload(emptyList(), "Caption", null))
        assertTrue(NativeMmsRead.hasPayload(emptyList(), "Subject only", 0L))
        assertTrue(NativeMmsRead.hasPayload(listOf("image/png"), "", null))
    }

    @Test fun preservesReadableCaptionDuringIncompleteRetries() {
        assertEquals("Caption", NativeMmsRead.repairedBody("Caption", "", false))
        assertEquals("Caption\nText", NativeMmsRead.repairedBody("Caption", "Caption\nText", false))
        assertEquals("First\nSecond", NativeMmsRead.repairedBody("Second", "First\nSecond", true))
        assertTrue(NativeMmsRead.safeExtension("WAV"))
        assertFalse(NativeMmsRead.safeExtension("/.."))
    }
}
