package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ComposeIndependentOwnersTest {
    @Test fun sameGenerationActivityReplacementSharesItsOwnerButADifferentEditorDoesNot() {
        val editors = ComposeRegularEditors()
        assertTrue(editors.attach(3, "logical-primary"))
        assertFalse(editors.attach(3, "different-sibling"))
        assertTrue(editors.attach(3, "logical-primary")) // overlap on rotation
        editors.detach(3, "logical-primary")
        editors.detach(3, "different-sibling") // not our lease
        assertFalse(editors.attach(3, "different-sibling"))
        assertTrue(editors.attach(4, "next-generation"))
        editors.detach(3, "logical-primary")
        assertTrue(editors.attach(3, "another"))
    }

    @Test fun aDetachedEditorDoesNotWriteTheSharedDraftOrStartFromItsText() {
        val compose = source("ComposeActivity.kt")
        assertTrue(compose.contains("else if (!transferredAdmissionDraft) {\n                detachedRegularDraft = true"))
        val privateEditor = compose.substringAfter("} else if (privateStandaloneEditor) {")
            .substringBefore("usesNewDraft = savedInstanceState")
        assertTrue(privateEditor.contains("if (!detachedRegularDraft) handleIncomingIntent()"))
        assertTrue(privateEditor.contains("ExternalShareSnapshot.readOwned(this, it)"))
        val draftSave = compose.substringAfter("private fun saveNewDraft(durable: Boolean = false)")
            .substringBefore("private fun clearNewDraft()")
        val privateGuard = draftSave.indexOf("if (privateStandaloneEditor ||")
        val durableWrite = draftSave.indexOf("prefs.saveThreadDraft(NEW_DRAFT_ID, baseline, next, durable = true)")
        val ordinaryWrite = draftSave.indexOf("prefs.saveDraftSnapshot(NEW_DRAFT_ID")
        assertTrue(privateGuard >= 0)
        assertTrue(durableWrite > privateGuard && ordinaryWrite > privateGuard)
        val back = compose.substringAfter("private fun goBack()").substringBefore("override fun onBackPressed()")
        assertTrue(back.contains("checkpointStandalone()"))
        assertTrue(back.contains("moveTaskToBack(true)"))
    }

    @Test fun genericExternalAndOldRawStateDoNotFallThroughToUnfencedSend() {
        val compose = source("ComposeActivity.kt")
        assertTrue(compose.contains("(externalEntry || detachedRegularDraft) && !transferredAdmissionDraft"))
        assertTrue(compose.contains("outState.putBoolean(LEGACY_EXTERNAL_FENCE, legacyExternalFence)"))
        val restore = compose.substringAfter("override fun onRestoreInstanceState")
            .substringBefore("override fun onSaveInstanceState")
        assertTrue(restore.contains("isSaveFromParentEnabled = false"))
        assertTrue(restore.indexOf("checkpointStandalone()") in 0 until restore.indexOf("holdAdmission("))
        val legacy = compose.substringAfter("private fun keepLegacyAdmissionDraft()")
            .substringBefore("private fun inspectAdmissionChat()")
        assertTrue(legacy.contains("compose_legacy_keep_warning"))
        assertFalse(legacy.contains("startComposeAdmission"))
        assertTrue(legacy.contains("saveExternalAsDraft()"))
    }

    @Test fun retiringPrivateSessionSuppressesStaleOnSaveAndRetainsOnlyTheFence() {
        val checkpoint = source("ExternalShareSnapshot.kt")
        val write = checkpoint.substringAfter("fun save(").substringBefore("fun readOwned(")
        assertTrue(write.indexOf("if (retired(atom))") in 0 until write.indexOf("atom.startWrite()"))
        val close = checkpoint.substringAfter("fun retireResolved(").substringBefore("fun prune(")
        assertTrue(close.indexOf("writeInt(RETIRED)") in 0 until close.indexOf("atom.finishWrite("))
        assertFalse(close.contains("atom.delete()"))
        val claim = checkpoint.substringAfter("fun claim(").substringBefore("fun discard(")
        assertTrue(claim.indexOf("if (retired(atom)) return null") in 0 until claim.indexOf("atom.delete()"))
    }

    @Test fun recoveredSourceDiscardConsultsRoomDraftsAndJournal() {
        val compose = source("ComposeActivity.kt")
        val prune = compose.substringAfter("private fun pruneLooseEditorParts(")
            .substringBefore("private fun discardNewDraft()")
        assertTrue(prune.contains("parts().countByPath("))
        assertTrue(prune.contains("ifNoDraftPartReference("))
        assertTrue(prune.contains("ifUnownedPart("))
        assertTrue(compose.substringAfter("private fun discardNewDraft()")
            .substringBefore("private fun checkpointForward").contains("pruneLooseEditorParts("))
    }

    private fun source(name: String): String {
        val path = "src/main/kotlin/com/shomer/messages/ui/$name"
        return File(path).takeIf { it.isFile }?.readText() ?: File("app", path).readText()
    }
}
