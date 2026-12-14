package com.shomer.messages.data

/** Evidence that a caller has one opportunity for a durable local admission. */
internal class LocalAdmissionEvidence(
    private val durableArm: () -> Unit = {},
    private val durableAcceptance: (Long) -> Unit = {},
) {
    var started: Boolean = false
        set(value) {
            // A failed ledger write must block the ensuing outbox insert.
            if (value && !field) durableArm()
            field = value
        }
    var acceptedId: Long? = null
        set(value) {
            field = value
            // Outbox owns the row already. If recording the result fails the
            // armed ledger stays unknown, and must not authorize another send.
            if (value != null) runCatching { durableAcceptance(value) }
        }
}

internal typealias ForwardWriteEvidence = LocalAdmissionEvidence
