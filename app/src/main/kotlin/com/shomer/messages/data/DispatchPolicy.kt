package com.shomer.messages.data

/** Persist one terminal result per part; duplicates and late results can't reverse it. */
internal object DispatchPolicy {
    private const val PENDING = '.'
    private const val OK = 'Y'
    private const val FAILED = 'N'

    fun pending(count: Int) = PENDING.toString().repeat(count.coerceAtLeast(1))

    fun part(previous: String, index: Int, ok: Boolean): String {
        if (previous.getOrNull(index) != PENDING) return previous
        return previous.replaceRange(index, index + 1, if (ok) OK.toString() else FAILED.toString())
    }

    fun deliveryPart(previous: String, index: Int, ok: Boolean): String {
        // A non-success status report can be temporary. Leave it unchanged
        // so a later definitive delivery report can advance it.
        return if (ok) part(previous, index, true) else previous
    }

    const val PREPARED = 0
    const val HANDOFF_STARTED = 1
    const val CONFIRMATION_UNKNOWN = 2

    fun recoverPending(sent: String, handoffState: Int): Pair<String, Int> = when {
        PENDING !in sent -> sent to handoffState
        handoffState == PREPARED -> sent.replace(PENDING, FAILED) to PREPARED
        else -> sent to CONFIRMATION_UNKNOWN
    }

    fun afterCallbackTimeout(sent: String, handoffState: Int): Int =
        if (handoffState == HANDOFF_STARTED && PENDING in sent) CONFIRMATION_UNKNOWN else handoffState

    fun dispatchStatus(sent: String, delivered: String, handoffState: Int = PREPARED): Int = when {
        PENDING in sent && handoffState == CONFIRMATION_UNKNOWN -> MsgStatus.SEND_UNCONFIRMED
        PENDING in sent -> MsgStatus.SENDING
        FAILED in sent && OK in sent -> MsgStatus.SEND_UNCONFIRMED // whole-message resend could duplicate sent parts
        FAILED in sent -> MsgStatus.FAILED
        delivered.isNotEmpty() && delivered.all { it == OK } -> MsgStatus.DELIVERED
        else -> MsgStatus.SENT
    }

    data class TargetState(val target: String, val token: String, val status: Int)

    /** A callback can update its own durable result but cannot publish queue
     *  state across the unclaimed handoff window. */
    fun canProjectCallback(activeToken: String, queueStatus: Int): Boolean =
        activeToken.isNotEmpty() && queueStatus != MsgStatus.CANCELED && queueStatus != MsgStatus.SEND_INTERRUPTED

    /** Current work wins for targets it owns. For non-participating historical
     *  targets we keep the strongest known evidence, independent of row order. */
    fun targetStates(activeToken: String, rows: List<TargetState>): Map<String, Int> =
        rows.groupBy { it.target }.mapValues { (_, attempts) ->
            val active = attempts.firstOrNull { activeToken.isNotEmpty() && it.token == activeToken }
            val best = attempts.maxBy { evidenceRank(it.status) }.status
            when (active?.status) {
                null -> best
                // A known complete earlier send still means this recipient
                // must not be retransmitted after a later definite failure.
                MsgStatus.FAILED -> best
                else -> active.status
            }
        }

    fun nextQueueStatus(current: Int, projected: Int): Int =
        if (current == MsgStatus.RETRYING && projected == MsgStatus.FAILED) current else projected

    private fun evidenceRank(status: Int): Int = when (status) {
        MsgStatus.READ_BY_RECIPIENT -> 6
        MsgStatus.DELIVERED -> 5
        MsgStatus.SENT -> 4
        MsgStatus.SEND_UNCONFIRMED -> 3
        MsgStatus.FAILED -> 2
        else -> 1
    }

    fun aggregate(statuses: Collection<Int>): Int = when {
        statuses.isEmpty() || statuses.any { it == MsgStatus.SENDING } -> MsgStatus.SENDING
        statuses.any { it == MsgStatus.SEND_UNCONFIRMED } -> MsgStatus.SEND_UNCONFIRMED
        statuses.any { it == MsgStatus.FAILED } -> MsgStatus.FAILED
        statuses.all { it == MsgStatus.READ_BY_RECIPIENT } -> MsgStatus.READ_BY_RECIPIENT
        statuses.all { it == MsgStatus.READ_BY_RECIPIENT || it == MsgStatus.DELIVERED } -> MsgStatus.DELIVERED
        else -> MsgStatus.SENT
    }

    fun legacyPhoneKey(address: String): String {
        val raw = address.trim().lowercase(java.util.Locale.ROOT)
        if ('@' in raw) return raw
        val digits = raw.filter(Char::isDigit)
        return digits.ifEmpty { raw }.takeLast(10)
    }

    fun wantsMms(addresses: List<String>, segments: Int, threshold: Int, groupMms: Boolean): Boolean =
        groupMms || segments > threshold || addresses.any { '@' in it }
}
