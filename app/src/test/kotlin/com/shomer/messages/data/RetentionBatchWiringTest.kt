package com.shomer.messages.data

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RetentionBatchWiringTest {
    private fun source(name: String): String {
        val relative = "src/main/kotlin/com/shomer/messages/data/$name"
        return listOf(File(relative), File("app/$relative")).first { it.isFile }.readText()
    }

    @Test fun retentionPagesAdvanceEvenWhenDeletesFailAndRecheckBeforeProviderWrite() {
        val repo = source("Repo.kt").substringAfter("private suspend fun trimCompletedHistory(")
            .substringBefore("private fun senderNameOf(")
        val dao = source("Db.kt")
        assertTrue(dao.contains("suspend fun retentionPage("))
        assertFalse(dao.contains("LIMIT -1 OFFSET :keep"))
        assertTrue(repo.contains("cursor = page.last()"))
        assertTrue(repo.indexOf("stillBeyondRetention") in 0 until repo.indexOf("deleteFromTelephony"))
        assertTrue(repo.indexOf("retentionVictim") in 0 until repo.indexOf("deleteFromTelephony"))
    }

    @Test fun staleBinSnapshotsCannotDeleteRestoredRows() {
        val repo = source("Repo.kt").substringAfter("suspend fun hardDeleteMessage(")
            .substringBefore("// ============================== Contact name cache")
        assertTrue(repo.indexOf("val deletedAt = row.deletedAt ?: return@withTransaction null") in
            0 until repo.indexOf("db.parts().deleteByMessage"))
        assertTrue(repo.contains("deletedAt >= expiredBefore"))
        assertTrue(repo.contains("expiredBinPage(cutoff, after, maxId, 32)"))
        assertTrue(repo.contains("expiredBefore = cutoff"))
        assertTrue(repo.indexOf("db.messages().hardDelete") in 0 until repo.indexOf("discardUnreferencedRetentionParts"))
    }
}
