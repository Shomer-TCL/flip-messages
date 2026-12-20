package com.shomer.messages.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoreSmsKeyTest {
    private val sent = RestoreSmsKey(1770000000123, "+15550000001", "Aa", true)

    @Test
    fun retryAfterPartialWriteSkipsOnlyRowsAlreadyInProvider() {
        val nextRecipient = sent.copy(address = "+15550000002")
        val nextMessage = sent.copy(date = sent.date + 1)
        val backup = listOf(sent, nextRecipient, sent, nextMessage)
        val stored = hashSetOf(sent) // first row committed before interruption

        assertEquals(listOf(nextRecipient, nextMessage), backup.filter(stored::add))
        assertTrue(backup.filter(stored::add).isEmpty()) // third attempt is a no-op
    }

    @Test
    fun sameTimestampAndBodyCanBeDifferentRecipientsOrDirections() {
        val seen = hashSetOf(sent)
        assertTrue(seen.add(sent.copy(address = "+15550000002")))
        assertTrue(seen.add(sent.copy(outgoing = false)))
        assertFalse(seen.add(sent.copy()))
    }

    @Test
    fun bodiesWithTheSameJavaHashDoNotCollide() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        val seen = hashSetOf(sent)
        assertTrue(seen.add(sent.copy(body = "BB")))
        assertFalse(seen.add(sent.copy()))
    }
}
