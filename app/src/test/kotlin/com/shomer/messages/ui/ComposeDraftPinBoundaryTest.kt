package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ComposeDraftPinBoundaryTest {
    @Test fun matchingBaselineBindsGenerationContentCursorAndNullableFields() {
        fun digest(body: String, recipients: String?, at: Int = 1, generation: Long = 4) =
            composeDraftBaselineHash(generation, body, "a.txt", at, at, recipients, "", 1)
        assertEquals(digest("old", "555"), digest("old", "555"))
        assertNotEquals(digest("old", "555"), digest("edited", "555"))
        assertNotEquals(digest("old", "555", 2), digest("old", "555"))
        assertNotEquals(digest("old", "555", generation = 5), digest("old", "555"))
        assertNotEquals(digest("old", null), digest("old", ""))
    }

    @Test fun pendingOwnerKeepsLeaseAcrossOldActivityDeathAndNewGenerationHasSeparateOwner() {
        val editors = ComposeRegularEditors()
        assertFalse(editors.retain(9, "old"))
        assertTrue(editors.attach(9, "old"))
        assertFalse(editors.retain(9, "other"))
        assertTrue(editors.retain(9, "old"))
        editors.detach(9, "old") // old Activity destroyed; worker is still pinning
        assertFalse(editors.attach(9, "other"))
        assertTrue(editors.attach(10, "new"))
        assertFalse(editors.attach(10, "old")) // old attempt cannot expose the new site's slot
        editors.detach(9, "old") // worker closes
        assertTrue(editors.attach(9, "other"))
    }

    @Test fun actualActivityCheckpointsAndPinsExactlyBeforeASendAndNeverSerializesHeldPayload() {
        val compose = source("ui/ComposeActivity.kt")
        val start = compose.substringAfter("private fun startComposeAdmission(").substringBefore("private fun start()")
        val checkpoint = start.indexOf("editors.prepare(")
        val owner = start.lastIndexOf("admissionToken = token")
        val worker = start.indexOf("queue.scope.launch(Dispatchers.IO)")
        val pin = start.indexOf("draftPrefs.pinComposeDraft(")
        val admission = start.indexOf("ComposeCarrierAdmission(store).submit")
        assertTrue(checkpoint >= 0 && checkpoint < owner && owner < worker && worker < pin && pin < admission)
        val save = compose.substringAfter("override fun onSaveInstanceState(")
        val held = save.substringAfter("if (admissionHeld && !legacyExternalFence)")
            .substringBefore("if (transferredAdmissionDraft")
        assertTrue(held.contains("outState.putBoolean(ADMISSION_HELD, true)"))
        assertTrue(held.contains("input.isSaveFromParentEnabled = false"))
        assertFalse(held.contains("DraftPrompt.encode"))
        assertFalse(held.contains("binding.bodyInput.text"))
        val transfer = compose.substringAfter("private suspend fun transferRejectedAdmission(")
            .substringBefore("private fun Prefs.StoredDraft.baselineHash")
        assertTrue(transfer.indexOf("liveRegularEditors.attach(generation, admissionSession)") in
            0 until transfer.indexOf("ComposeAdmissionDisposition"))
    }

    @Test fun allRetentionPathsCheckJournalForDirectPartsWithoutTouchingOtherArchives() {
        val repo = source("data/Repo.kt")
        val cleanup = repo.substringAfter("private suspend fun discardUnreferencedRetentionParts")
            .substringBefore("private fun senderNameOf")
        assertTrue(cleanup.contains("db.parts().countByPath"))
        assertTrue(cleanup.contains("prefs.ifNoDraftPartReference"))
        assertTrue(cleanup.contains("if (file.parentFile == directParts)"))
        assertTrue(cleanup.contains("admission.ifUnownedPart(file.name)"))
        assertTrue(cleanup.contains("else runCatching { file.delete() }"))
        assertTrue(repo.contains("discardUnreferencedRetentionParts(removed.second, Prefs.get(context))"))
    }

    private fun source(relative: String): String {
        val path = "src/main/kotlin/com/shomer/messages/$relative"
        return File(path).takeIf { it.isFile }?.readText() ?: File("app", path).readText()
    }
}
