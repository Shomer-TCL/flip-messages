package com.shomer.messages.data

internal object RestoreResultPolicy {
    /** Expected privacy exclusions (protected settings, retained drafts) are not failures. */
    fun complete(
        importComplete: Boolean,
        rejectedMessages: Int,
        rejectedDrafts: Int,
        settingsPresent: Boolean,
        settingsAppliedOrSafelySkipped: Boolean
    ): Boolean = importComplete && rejectedMessages == 0 && rejectedDrafts == 0 &&
        (!settingsPresent || settingsAppliedOrSafelySkipped)
}
