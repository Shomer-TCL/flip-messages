package com.shomer.messages.data

import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class RestoreBudgetTest {
    @Test fun entryExactlyAtLimitIsAccepted() {
        val input = RestoreBudget(maxBytes = 3).entry(ByteArrayInputStream(byteArrayOf(7, 8, 9)), 3)
        assertArrayEquals(byteArrayOf(7, 8, 9), input.readBytes())
        assertEquals(-1, input.read())
    }

    @Test fun expansionBeyondOneEntryLimitIsRejected() {
        expectLimit {
            RestoreBudget(maxBytes = 10).entry(ByteArrayInputStream(ByteArray(4)), 3).readBytes()
        }
    }

    @Test fun expansionAcrossMultipleEntriesIsCapped() {
        val budget = RestoreBudget(maxBytes = 5)
        assertEquals(3, budget.entry(ByteArrayInputStream(ByteArray(3)), 4).readBytes().size)
        expectLimit { budget.entry(ByteArrayInputStream(ByteArray(3)), 4).readBytes() }
    }

    @Test fun entryAndRecordCountsAreIndependent() {
        val budget = RestoreBudget(maxEntries = 1, maxRecords = 2)
        budget.entry(ByteArrayInputStream(byteArrayOf()), 10)
        expectLimit { budget.entry(ByteArrayInputStream(byteArrayOf()), 10) }
        repeat(2) { budget.record() }
        expectLimit { budget.record() }
    }

    @Test fun checksCancellationDuringExpansionNotOnlyBetweenEntries() {
        class Cancelled : Exception()
        var canceled = false
        val budget = RestoreBudget(checkCancelled = { if (canceled) throw Cancelled() })
        val input = budget.entry(ByteArrayInputStream(byteArrayOf(1, 2)), 2)
        assertEquals(1, input.read())
        canceled = true
        try {
            input.read()
            fail("read after cancellation")
        } catch (_: Cancelled) {}
    }

    @Test fun restoreDoesNotStartWhileAnotherIsActive() {
        val gate = RestoreGate()
        assertTrue(gate.enter())
        assertFalse(gate.enter())
        gate.leave()
        assertTrue(gate.enter())
    }

    private fun expectLimit(block: () -> Unit) {
        try {
            block()
            fail("read past restore limit")
        } catch (_: RestoreTooLarge) {}
    }
}
