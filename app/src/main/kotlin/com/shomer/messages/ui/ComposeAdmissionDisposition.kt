package com.shomer.messages.ui

/**
 * A receipt/lease can be released only after its matching durable editor or
 * draft disposition. No pending or uncertain write authorizes this step.
 * The callback runs outside the journal lock to avoid a lock cycle with
 * attachment cleanup (which holds draft ownership while reading the journal).
 */
internal class ComposeAdmissionDisposition(private val journal: ComposeAdmissionJournal) {
    fun settle(entry: ComposeAdmissionJournal.Entry, disposeMatchingOwner: () -> Boolean,
               discardUnownedEditor: (String) -> Unit): Boolean {
        if (entry.state != ComposeAdmissionJournal.State.ACCEPTED &&
            entry.state != ComposeAdmissionJournal.State.REJECTED) return false
        val current = (journal.lookup(entry.owner, entry.token) as? ComposeAdmissionJournal.Lookup.Found)?.entry
        if (entry != current || !disposeMatchingOwner()) return false
        if (!journal.acknowledge(entry.owner, entry.token)) return false
        discardUnownedEditor(entry.editor)
        return true
    }
}
