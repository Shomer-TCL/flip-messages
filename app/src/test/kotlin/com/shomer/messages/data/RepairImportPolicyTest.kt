package com.shomer.messages.data

import org.junit.Assert.assertEquals
import org.junit.Test

class RepairImportPolicyTest {
    @Test fun repairCopiesSmsHistoryButNeverDraftOrQueuedWork() {
        assertEquals(listOf(1, 2, 5), (0..7).filter(RepairImportPolicy::isCompletedSms))
    }

    @Test fun repairCopiesOnlyMaterializedMmsHistory() {
        val accepted = (128..136).flatMap { pdu ->
            (0..6).filter { RepairImportPolicy.isCompletedMms(pdu, it) }.map { pdu to it }
        }
        assertEquals(listOf(128 to 2, 128 to 5, 132 to 1), accepted)
    }
}
