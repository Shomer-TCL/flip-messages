package com.shomer.messages.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class IncomingMmsCacheTest {
    @Test fun onlyManagedIncomingFilenamesIdentifyAProviderPart() {
        val get = IncomingMmsCache::providerPartId
        assertEquals(42L, get("m7_p42.jpg", 7L))
        assertEquals(42L, get("m7_p42_repair123.amr", 7L))
        listOf("m8_p42.jpg", "m7_p42_repair.jpg", "cam_42.jpg", "attachment_42.jpg",
            "fwd_m7_p42.jpg", "../m7_p42.jpg", ".m7_p42.pending", "m7_p42.jpg.bak")
            .forEach { assertNull(it, get(it, 7L)) }
    }

    @Test fun compareRequiresSameBytesAndEndOfBothStreams() {
        val bytes = ByteArray(9000) { (it % 239).toByte() }
        fun equal(other: ByteArray) = IncomingMmsCache.sameBytes(
            ByteArrayInputStream(bytes), ByteArrayInputStream(other), bytes.size.toLong()
        )
        assertTrue(equal(bytes.copyOf()))
        assertFalse(equal(bytes + byteArrayOf(1)))
        assertFalse(equal(bytes.copyOf(bytes.size - 1)))
        assertFalse(equal(bytes.copyOf().apply { this[8200] = -1 }))
    }

    @Test fun restoreRejectsPartialOrLargerSource() {
        val correct = ByteArray(9001) { (it % 251).toByte() }
        val sink = ByteArrayOutputStream()
        assertTrue(IncomingMmsCache.copyExact(ByteArrayInputStream(correct), sink, 9001))
        assertArrayEquals(correct, sink.toByteArray())
        assertFalse(IncomingMmsCache.copyExact(ByteArrayInputStream(correct), ByteArrayOutputStream(), 9000))
        assertFalse(IncomingMmsCache.copyExact(ByteArrayInputStream(correct), ByteArrayOutputStream(), 9002))
        assertFalse(IncomingMmsCache.copyExact(ByteArrayInputStream(correct), ByteArrayOutputStream(), IncomingMmsCache.MAX_BYTES + 1))
    }
}
