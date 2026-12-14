package com.shomer.messages.ui

import com.shomer.messages.data.LocalAdmissionEvidence
import kotlinx.coroutines.CancellationException

/**
 * Drive an already claimed, explicit local admission. A reopened editor
 * reads [status] only; it must not invoke [submit] on startup or reattachment.
 * The queue must use the evidence at the actual Room insertion boundary.
 */
internal class ComposeCarrierAdmission(private val journal: ComposeAdmissionJournal) {
    sealed interface Outcome {
        data class Accepted(val receipt: ComposeAdmissionJournal.Receipt) : Outcome
        data object Rejected : Outcome
        data object Unknown : Outcome
    }

    fun status(owner: ComposeAdmissionJournal.Owner, token: String): Outcome {
        val found = journal.lookup(owner, token) as? ComposeAdmissionJournal.Lookup.Found
            ?: return Outcome.Unknown
        return when (found.entry.state) {
            ComposeAdmissionJournal.State.ACCEPTED -> Outcome.Accepted(checkNotNull(found.entry.receipt))
            ComposeAdmissionJournal.State.REJECTED -> Outcome.Rejected
            else -> Outcome.Unknown
        }
    }

    suspend fun submit(owner: ComposeAdmissionJournal.Owner, token: String, conversation: Long,
                       queue: suspend (LocalAdmissionEvidence) -> Long?): Outcome {
        val found = journal.lookup(owner, token) as? ComposeAdmissionJournal.Lookup.Found
            ?: return Outcome.Unknown
        if (found.entry.state != ComposeAdmissionJournal.State.PREPARED) return status(owner, token)
        if (conversation <= 0 || found.entry.destination != 0L && found.entry.destination != conversation) {
            journal.rejectUnarmed(owner, token)
            return status(owner, token)
        }
        val evidence = LocalAdmissionEvidence(
            durableArm = { check(journal.arm(owner, token)) },
            durableAcceptance = { message ->
                journal.accept(owner, token, ComposeAdmissionJournal.Receipt(conversation, message))
            },
        )
        try {
            queue(evidence)
        } catch (cancel: CancellationException) {
            // Resolving an unarmed claim on lifecycle cancellation is safe. An
            // armed write stays unknown unless the real insertion gave a receipt.
            if (!evidence.started) journal.rejectUnarmed(owner, token)
            throw cancel
        } catch (_: Exception) {
            // Consult durable evidence below; an exception after insertion can
            // be an accepted item, while an armed exception remains unknown.
        }
        if (!evidence.started) journal.rejectUnarmed(owner, token)
        return status(owner, token)
    }
}
