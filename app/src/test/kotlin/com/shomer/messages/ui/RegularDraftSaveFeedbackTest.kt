package com.shomer.messages.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RegularDraftSaveFeedbackTest {
    @Test fun backgroundRejectionWaitsForReturnAndWarnsOnlyOnce() {
        val feedback = RegularDraftSaveFeedback()
        assertFalse(feedback.afterSave(rejected = true, showNow = false))
        assertTrue(feedback.onResume(stillEditing = true))
        assertFalse(feedback.onResume(stillEditing = true))
    }

    @Test fun explicitWarningDoesNotRepeatOnResume() {
        val feedback = RegularDraftSaveFeedback()
        feedback.afterSave(rejected = true, showNow = false)
        assertTrue(feedback.afterSave(rejected = true, showNow = true))
        assertFalse(feedback.onResume(stillEditing = true))
    }

    @Test fun laterSuccessfulSaveCancelsDeferredWarning() {
        val feedback = RegularDraftSaveFeedback()
        feedback.afterSave(rejected = true, showNow = false)
        assertFalse(feedback.afterSave(rejected = false, showNow = false))
        assertFalse(feedback.onResume(stillEditing = true))
    }

    @Test fun heldOrClosedEditorDoesNotGetAnOldWarning() {
        val feedback = RegularDraftSaveFeedback()
        feedback.afterSave(rejected = true, showNow = false)
        assertFalse(feedback.onResume(stillEditing = false))
        assertFalse(feedback.onResume(stillEditing = true))
    }
}
