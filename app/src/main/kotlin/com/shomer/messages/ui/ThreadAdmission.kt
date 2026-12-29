package com.shomer.messages.ui

import android.content.Context
import com.shomer.messages.data.Repo
import com.shomer.messages.data.LocalAdmissionEvidence
import com.shomer.messages.util.Prefs

/** Existing-thread submission uses the same write-ahead custody and exact receipt
 * as the new-message composer. Reopening never issues a second carrier write. */
internal class ThreadAdmission(
    context: Context,
    private val queue: suspend (Long, ForwardHandoff.State, Long?, LocalAdmissionEvidence) -> Long?,
) {
    constructor(context: Context, repo: Repo) : this(context, { conversation, state, sendAt, evidence ->
        repo.queueComposeAdmission(conversation, state.text, state.attachments, null, sendAt, evidence,
            Repo.ThreadSendRoute(state.recipients.toList(), state.mode))
    })
    private val app = context.applicationContext
    private val prefs = Prefs.get(app)
    private val journal = PrivateComposeAdmissionStore.journal(app)
    private val editors = ComposeAdmissionEditor(app, journal)

    data class Resolution(val editable: Boolean, val acceptedId: Long? = null)

    fun recover(conversation: Long): Resolution = recover(conversation, null)

    private fun recover(conversation: Long, expectedToken: String?): Resolution {
        val lookup = journal.lookupThread(conversation)
        if (lookup == ComposeAdmissionJournal.Lookup.Editable) return Resolution(true)
        var entry = (lookup as? ComposeAdmissionJournal.Lookup.Found)?.entry ?: return Resolution(false)
        if (expectedToken != null && entry.token != expectedToken) return Resolution(false)
        if (ComposeAdmissionInProcess.running.value[entry.owner] == entry.token) return Resolution(false)
        if (entry.state == ComposeAdmissionJournal.State.PREPARED) {
            if (!journal.rejectUnarmed(entry.owner, entry.token)) return Resolution(false)
            entry = (journal.lookup(entry.owner, entry.token) as? ComposeAdmissionJournal.Lookup.Found)?.entry
                ?: return Resolution(false)
        }
        if (entry.state == ComposeAdmissionJournal.State.ARMED) return Resolution(false)
        val receipt = entry.receipt
        val settled = ComposeAdmissionDisposition(journal).settle(entry, {
            if (receipt != null) {
                val snapshot = editors.read(entry) ?: return@settle false
                prefs.disposeAcceptedThreadDraft(conversation, entry.owner.generation, entry.token,
                    snapshot.text, DraftPrompt.encode(snapshot.attachments))
            } else prefs.releaseRejectedComposePin(conversation, entry.owner.generation, entry.token)
        }, editors::discardSettled)
        return Resolution(settled, receipt?.message)
    }

    suspend fun submit(conversation: Long, expected: Prefs.StoredDraft, submitted: Prefs.StoredDraft,
                       state: ForwardHandoff.State, sendAt: Long?): Resolution {
        val owner = ComposeAdmissionJournal.Owner(ComposeAdmissionJournal.Kind.THREAD, expected.generation, conversation.toString())
        val token = ForwardHandoff.newToken()
        if (!ComposeAdmissionInProcess.start(owner, token)) return Resolution(false)
        try {
            if (journal.lookupThread(conversation) == ComposeAdmissionJournal.Lookup.Editable &&
                editors.prepare(owner, token, conversation, state) != null) {
                if (!prefs.pinComposeDraft(conversation, expected, token, submitted)) {
                    journal.rejectUnarmed(owner, token)
                } else {
                    ComposeCarrierAdmission(journal).submit(owner, token, conversation) { evidence ->
                        queue(conversation, state, sendAt, evidence)
                    }
                }
            }
        } finally {
            ComposeAdmissionInProcess.finish(owner, token)
        }
        return recover(conversation, token)
    }
}
