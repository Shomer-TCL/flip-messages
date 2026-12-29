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

    @Test fun freshPrivacyPolicyRevokesOldWindowBeforeSuspendingOrPublishing() {
        val thread = source("ui/ThreadActivity.kt")
        val fence = thread.substringAfter("private fun canViewFilteredThread").substringBefore("private suspend fun applyComposerPolicy")
        assertTrue(fence.contains("publishedWindowPolicy?.let { it != livePolicy } == true"))
        assertTrue(fence.contains("binding.msgList.visibility = View.INVISIBLE"))
        assertTrue(fence.contains("windowRevision++"))
        assertTrue(fence.contains("viewportNavigation++"))
        assertTrue(fence.contains("adapter.rows = rows"))
        assertTrue(fence.contains("selectionAction?.cancel()"))
        assertTrue(thread.substringAfter("private fun pressMessage").substringBefore("private suspend fun currentVisibleRow").contains("publishedWindowPolicy == null"))
        assertTrue(thread.substringAfter("private fun holdMessage").substringBefore("private fun holdVisibleMessage").contains("publishedWindowPolicy == null"))
        val action = thread.substringAfter("private suspend fun currentVisibleRow").substringBefore("private fun pressVisibleMessage")
        assertTrue(action.indexOf("conversations().byId(convoId)") in 0 until action.indexOf("messages().visibleById"))
        assertTrue(action.contains("(liveConversation.filtered to liveConversation.walled) != authorizedPolicy"))
        assertTrue(action.contains("liveConversation.filtered && !liveConversation.walled && !unlockedFilter"))
        val refresh = thread.substringAfter("private fun onDataChanged").substringBefore("// ============================== compose")
        assertTrue(refresh.indexOf("canViewFilteredThread(it)") in 0 until refresh.indexOf("applyComposerPolicy(it)"))
        val apply = thread.substringAfter("private suspend fun applyWindow").substringBefore("private fun loadLatest")
        assertTrue(apply.indexOf("!canViewFilteredThread(live)") in 0 until apply.indexOf("publishedWindowPolicy = window.policy"))
        assertTrue(apply.indexOf("publishedWindowPolicy = window.policy") in 0 until apply.indexOf("binding.msgList.visibility = View.VISIBLE"))
        val sync = source("data/Repo.kt").substringAfter("private suspend fun syncRecentPass")
        assertTrue(sync.contains("for (id in changed) refreshConversationSummary(id)"))
        assertFalse(sync.contains("for (id in changed) refreshConversation(id)"))
    }

    @Test fun styleChangeOnlyRebindsAfterFreshProofAndOnce() {
        val thread = source("ui/ThreadActivity.kt")
        val apply = thread.substringAfter("private suspend fun applyWindow").substringBefore("private fun loadLatest")
        assertTrue(apply.contains("if (styleRefreshRequested || lastBoundRowStyle == null) rowStyleSignature() else null"))
        assertTrue(apply.contains("useSubmit && diff != null && !styleChanged"))
        assertTrue(apply.indexOf("!canViewFilteredThread(live)") in 0 until apply.indexOf("val checkedStyle"))
        assertTrue(apply.indexOf("adapter.notifyDataSetChanged()") in 0 until apply.indexOf("styleRefreshRequested = false"))
        val styles = thread.substringAfter("private fun pickMessageStyle").substringBefore("private fun refreshConvoState")
        assertTrue(styles.contains("requestAuthorizedStyleRefresh()"))
        assertFalse(styles.contains("adapter.notifyDataSetChanged()"))
        val signature = thread.substringAfter("private fun rowStyleSignature").substringBefore("private fun requestAuthorizedStyleRefresh")
        for (name in listOf("msgTextSp", "timeTextSp", "thumbMaxDp", "messageStyle", "sentColor", "incomingColor", "currentBackdropColor()"))
            assertTrue(signature.contains(name))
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
