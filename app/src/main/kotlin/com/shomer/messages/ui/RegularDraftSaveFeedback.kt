package com.shomer.messages.ui

/** Keeps a warning for this editor instance only; it never retries a save. */
internal class RegularDraftSaveFeedback {
    private var pending = false

    fun afterSave(rejected: Boolean, showNow: Boolean): Boolean {
        pending = rejected && !showNow
        return rejected && showNow
    }

    fun onResume(stillEditing: Boolean): Boolean {
        val show = pending && stillEditing
        pending = false
        return show
    }
}
