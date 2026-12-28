package com.shomer.messages.data

import org.junit.Assert.*
import org.junit.Test

class AutoReplyTicketTest {
    private val ticket = AutoReplyTicket(
        "01234567-89ab-cdef-0123-456789abcdef", 5, 4, "a".repeat(64), "b".repeat(64),
        false, 100_000L, 120_000L, 5_000_000L, 10)

    @Test fun exactElapsedWindowRejectsEarlyLateOrRebootedAlarms() {
        assertFalse(ticket.ready(219_999, 5_119_999, 10))
        assertTrue(ticket.ready(220_000, 5_120_000, 10))
        assertTrue(ticket.ready(250_000, 5_150_000, 10))
        assertFalse(ticket.ready(250_001, 5_150_001, 10))
        assertFalse(ticket.ready(220_000, 5_120_000, 11))
        assertFalse(ticket.ready(220_000, 4_999_999, 10))
        assertFalse(ticket.ready(99_999, 5_000_001, 10))
    }

    @Test fun fallbackBootEvidenceRejectsOldClockEpochAndZeroDelayIsImmediate() {
        val fallback = ticket.copy(bootCount = -1, delayMs = 0)
        assertTrue(fallback.ready(100_000, 5_000_000, -1))
        assertFalse(fallback.ready(110_000, 5_060_001, -1))
        assertFalse(fallback.ready(150_000, 5_050_000, -1))
    }

    @Test fun serializedTicketCarriesOnlyOpaqueProofAndRejectsMalformedValues() {
        assertEquals(ticket, AutoReplyTicket.decode(ticket.encode()))
        assertNull(AutoReplyTicket.decode(ticket.copy(delayMs = 120_001L).encode()))
        assertNull(AutoReplyTicket.decode(ticket.copy(nonce = "fake").encode()))
        assertNull(AutoReplyTicket.decode(ticket.copy(sourceProof = "a number or raw text").encode()))
    }

    @Test fun configurationFingerprintStableAcrossOrderAndTypeSensitive() {
        val first = linkedMapOf("a" to linkedSetOf("z", "x"), "b" to "5", "c" to true)
        val reordered = linkedMapOf("c" to true, "a" to linkedSetOf("x", "z"), "b" to "5")
        assertEquals(AutoReplyTicket.configurationProof(first), AutoReplyTicket.configurationProof(reordered))
        assertNotEquals(AutoReplyTicket.configurationProof(first),
            AutoReplyTicket.configurationProof(reordered + ("b" to 5)))
        assertNotEquals(AutoReplyTicket.configurationProof(first),
            AutoReplyTicket.configurationProof(reordered + ("a" to setOf("z"))))
    }
}
