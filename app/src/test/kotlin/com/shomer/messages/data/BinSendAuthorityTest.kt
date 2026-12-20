package com.shomer.messages.data

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class BinSendAuthorityTest {
    private fun source(file: String) = listOf(
        File("src/main/kotlin/com/shomer/messages/data/$file"),
        File("app/src/main/kotlin/com/shomer/messages/data/$file")
    ).first { it.isFile }.readText()

    @Test fun trashAndExactRestoreRevokeSendAuthorityWithTheVisibilityWrite() {
        val db = source("Db.kt")
        assertTrue(db.contains("SET deletedAt = :now, locked = 0, \" + REVOKE_BIN_SEND"))
        assertTrue(db.contains("SET deletedAt = NULL, \" + REVOKE_BIN_SEND"))
        assertTrue(db.contains("WHERE id = :id AND deletedAt = :deletedAt"))
        val authority = db.substringAfter("private const val REVOKE_BIN_SEND").substringBefore("// Canonical")
        assertTrue(authority.contains("WHEN status IN (6, 13, 14) THEN 5"))
        assertTrue(authority.contains("WHEN status = 8 THEN 12"))
        assertTrue(authority.contains("WHEN status IN (1, 9) THEN CASE WHEN dispatchToken = '' THEN 12 ELSE 11 END"))
        assertTrue(authority.contains("scheduledAt = CASE WHEN isMine = 1 AND status IN (6, 13, 14)"))
        val repo = source("Repo.kt")
        val restore = repo.substringAfter("suspend fun restoreMessage(").substringBefore("suspend fun hardDeleteMessage")
        assertTrue(restore.contains("if (expectedDeletedAt != null && deletedAt != expectedDeletedAt)"))
        assertTrue(restore.contains("db.messages().restore(messageId, deletedAt)"))
        assertFalse(restore.contains("setAlarm("))
        assertFalse(restore.contains("armAutomaticRetry("))
    }
}
