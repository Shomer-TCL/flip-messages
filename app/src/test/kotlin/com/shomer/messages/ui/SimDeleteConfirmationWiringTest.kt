package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SimDeleteConfirmationWiringTest {
    private fun source(name: String) = listOf(
        File("src/main/kotlin/com/shomer/messages/ui/$name"),
        File("app/src/main/kotlin/com/shomer/messages/ui/$name")
    ).first { it.isFile }.readText()

    @Test fun simDeleteUsesTheCancelFirstGuardOnlyAfterChoosingDelete() {
        val reading = source("SimMessagesActivity.kt").substringAfter("private fun read(row: SimRecord)")
            .substringBefore("private fun deleteConfirmed")
        val opener = reading.substringBefore("if (deletable(row))")
        val confirm = reading.substringAfter("if (deletable(row))")
        assertFalse(opener.contains(".destructive()"))
        assertFalse(opener.contains("deleteConfirmed(row)"))
        assertTrue(confirm.contains("DsmsAlertBuilder(this).destructive()"))
        assertTrue(confirm.contains(".setNegativeButton(android.R.string.cancel, null)"))
        assertTrue(confirm.contains(".setPositiveButton(\"Delete\") { _, _ -> deleteConfirmed(row) }"))
    }
}
