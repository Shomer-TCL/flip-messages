package com.shomer.messages.ui

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ProjectionTransactionWiringTest {
    private fun source(name: String): String {
        val rel = "src/main/kotlin/com/shomer/messages/$name"
        val local = File(rel)
        return if (local.isFile) local.readText() else File("app", rel).readText()
    }

    @Test fun threadSnapshotCannotWaitOnAttachmentMutexOrProvider() {
        val reader = source("ui/ThreadSnapshotReader.kt")
        assertTrue(reader.contains("db.parts().visibleByMessages(ids)"))
        assertTrue(reader.contains("db.elements().visibleByMessages(ids)"))
        assertFalse(reader.contains("restoreIncomingMmsCopies("))
        assertFalse(reader.contains("contentResolver"))
        assertFalse(reader.contains("withLock"))
        val thread = source("ui/ThreadActivity.kt")
        val prepare = thread.substringAfter("private suspend fun prepareWindow").substringBefore("private suspend fun applyWindow")
        assertTrue(prepare.contains("ThreadSnapshotReader.read"))
        assertFalse(prepare.contains("restoreIncomingMmsCopies("))
        assertTrue(thread.contains("recoverVisibleParts(window.rows)"))
        assertTrue(thread.contains("wasTailWindow) original + dao.newerThan"))
        assertTrue(thread.contains("MessageAdapter.prepareDiff"))
    }

    @Test fun summaryAndProviderReconciliationKeepWorkSeparated() {
        val repo = source("data/Repo.kt")
        val atomic = repo.substringAfter("internal suspend fun refreshConversationSummary").substringBefore("suspend fun refreshConversation(")
        assertTrue(atomic.contains("db.withTransaction"))
        assertTrue(atomic.contains("updateSummary"))
        assertFalse(atomic.contains("maybeTrimConversation"))
        assertFalse(atomic.contains("withLock"))
        assertTrue(repo.contains("scheduleCommittedRetention(convoId)"))
        assertTrue(repo.contains("retentionWorker"))
        val backup = source("data/BackupHelper.kt")
        val staging = backup.substringAfter("val scheduledTargets =").substringBefore("repo.db.withTransaction")
        assertTrue(staging.contains("getOrCreateConversation"))
        assertTrue(source("App.kt").contains("pendingSyncSince + 5000L"))
    }
}
