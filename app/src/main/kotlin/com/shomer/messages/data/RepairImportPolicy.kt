package com.shomer.messages.data

/** Phone-store row kinds safe to import as history without sending or reconciling them. */
internal object RepairImportPolicy {
    // Telephony.Sms message types: inbox, sent, failed; never draft/outbox/queued.
    fun isCompletedSms(type: Int) = type == 1 || type == 2 || type == 5

    // Retrieve-Conf in inbox; Send-Req in sent/failed boxes. Never notification
    // stubs, reports, incomplete PDUs or system outbox rows.
    fun isCompletedMms(pduType: Int, box: Int) =
        (pduType == 132 && box == 1) || (pduType == 128 && (box == 2 || box == 5))
}
