package com.shomer.messages.data

import android.provider.Telephony

/** Only a freshly verified native SendReq in Sent and a unique, exact
 * historical dispatch can authorize modern MMS receipt/echo ownership. */
internal object MmsSentDispatchProof {
    sealed interface Result {
        data object NoLedger : Result
        data object Refused : Result
        data class Exact(val attempt: OutgoingDispatch) : Result
    }

    fun verifiedSent(snapshot: ProviderMessageIdentity.Snapshot, carrierId: String, line: Int): Boolean =
        snapshot.id > 0 && snapshot.isMms && snapshot.canDelete && !snapshot.isIncoming &&
            line >= 0 && snapshot.line == line && carrierId.isNotBlank() && snapshot.carrierId == carrierId &&
            snapshot.cells["msg_box"] == Telephony.Mms.MESSAGE_BOX_SENT.toString() &&
            snapshot.cells["m_type"] == "128"

    fun resolve(rows: List<OutgoingDispatch>, sent: ProviderMessageIdentity.Snapshot,
                recipient: String?, normalize: (String) -> String): Result {
        if (!verifiedSent(sent, sent.carrierId.orEmpty(), sent.line)) return Result.Refused
        if (rows.isEmpty()) return Result.NoLedger
        val exact = rows.singleOrNull() ?: return Result.Refused
        if (!exact.isMms || exact.providerId != sent.id || exact.providerFingerprint != sent.fingerprint ||
            exact.handoffState !in setOf(DispatchPolicy.HANDOFF_STARTED, DispatchPolicy.CONFIRMATION_UNKNOWN) ||
            (recipient != null && exact.target.isNotEmpty() && normalize(exact.target) != recipient))
            return Result.Refused
        return Result.Exact(exact)
    }

    /** A historical receipt may advance a known complete prior attempt, never
     * a PREPARED or merely failed/unconfirmed attempt superseded by a retry. */
    fun ownsCurrent(attempt: OutgoingDispatch, activeToken: String): Boolean =
        activeToken.isNotBlank() &&
            (attempt.token == activeToken || (attempt.sent.isNotEmpty() && attempt.sent.all { it == 'Y' }))

    fun sameAttempt(first: OutgoingDispatch, second: OutgoingDispatch): Boolean =
        first.messageId == second.messageId && first.target == second.target && first.token == second.token &&
            first.isMms == second.isMms && first.providerId == second.providerId &&
            first.providerFingerprint == second.providerFingerprint
}
