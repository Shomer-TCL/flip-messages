package com.shomer.messages.data

/** Additive reconciliation: a restore never overrides newer local dispatch evidence. */
internal object RestoreMetadataPolicy {
    data class Archived(val locked: Boolean, val status: Int, val recipients: String, val debug: String) {
        val useful get() = locked || recipients.isNotBlank() || debug.isNotBlank() ||
            status == MsgStatus.DELIVERED || status == MsgStatus.READ_BY_RECIPIENT || status == MsgStatus.FAILED
    }

    data class Changes(val lock: Boolean, val status: Int?, val recipients: String?, val debug: String?)

    fun merge(row: MessageEntity, source: Archived, appCreated: Boolean, newNativeInsert: Boolean): Changes {
        if (row.deletedAt != null) return Changes(false, null, null, null)
        val sameHistoricSend = row.isMine && row.dispatchToken.isBlank()
        val upgrade = sameHistoricSend && row.status == MsgStatus.SENT && row.recipientStatuses.isBlank() &&
            row.deliveryDebug.isBlank()
        val status = if (upgrade && (source.status == MsgStatus.DELIVERED ||
                source.status == MsgStatus.READ_BY_RECIPIENT ||
                (newNativeInsert && source.status == MsgStatus.FAILED))) source.status else null
        val compatible = sameHistoricSend && (row.status == source.status || status != null)
        return Changes(
            lock = source.locked && appCreated && !row.locked,
            status = status,
            recipients = source.recipients.takeIf {
                compatible && row.recipientStatuses.isBlank() && it.isNotBlank()
            },
            debug = source.debug.takeIf { compatible && row.deliveryDebug.isBlank() && it.isNotBlank() }
        )
    }
}
