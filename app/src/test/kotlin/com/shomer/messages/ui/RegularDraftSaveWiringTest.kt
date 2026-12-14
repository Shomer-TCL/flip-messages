package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class RegularDraftSaveWiringTest {
    private val source = listOf(
        File("src/main/kotlin/com/shomer/messages/ui/ComposeActivity.kt"),
        File("app/src/main/kotlin/com/shomer/messages/ui/ComposeActivity.kt")
    ).first { it.isFile }.readText()

    @Test fun regularBackStopsBeforeFinishWhenSaveIsRejected() {
        val back = source.substringAfter("private fun goBack()").substringBefore("override fun onBackPressed()")
        val guard = back.indexOf("if (!saveNewDraftOrNotify()) return")
        assertTrue(guard >= 0)
        assertTrue(back.indexOf("finish()", startIndex = guard) > guard)
    }

    @Test fun aReportedSaveFailureDoesNotBypassSnapshotOwnership() {
        val save = source.substringAfter("private fun saveNewDraft(): Boolean").substringBefore("private fun clearNewDraft()")
        assertTrue("regularEditorLease != generation" in save)
        assertTrue("expected = baseline)) return false" in save)
        assertTrue("toastShort(R.string.compose_regular_draft_save_failed)" in save)
        assertTrue(save.indexOf("expected = baseline") < save.indexOf("return true"))
    }
}
