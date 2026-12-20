package com.shomer.messages.data

import android.content.ContentValues
import android.content.Context
import android.provider.Telephony

/** No message body or address is queued. The provider ID is only a locator. */
data class NativeReadTarget(
    val id: Long,
    val convoId: Long,
    val telephonyId: Long?,
    val telephonyIsMms: Boolean,
    val providerFingerprint: String?
) {
    fun stillRead(message: MessageEntity): Boolean =
        id == message.id && convoId == message.convoId && message.read && !message.isMine &&
            message.deletedAt == null && !message.blockedByKeyword && telephonyId != null &&
            message.telephonyId == telephonyId && message.telephonyIsMms == telephonyIsMms &&
            providerFingerprint != null && message.providerFingerprint == providerFingerprint

    internal fun exactIncoming(snapshot: ProviderMessageIdentity.Snapshot): Boolean =
        snapshot.id == telephonyId && snapshot.isMms == telephonyIsMms &&
            snapshot.matchesVerified(providerFingerprint, expectedMine = false) &&
            (!snapshot.isMms || snapshot.cells["m_type"] == "132") // RetrieveConf, never a pending push.
}

internal object NativeReadProjection {
    fun canWrite(context: Context): Boolean = runCatching {
        Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
    }.getOrDefault(false)

    /**
     * Project READ/SEEN only; do not set an MMS report bit or send any carrier
     * packet. The provider compare-and-set closes its own row-reuse window.
     */
    fun mark(context: Context, target: NativeReadTarget) {
        val id = target.telephonyId ?: return
        val snapshot = ProviderMessageIdentity.read(context, target.telephonyIsMms, id) ?: return
        if (!target.exactIncoming(snapshot) || !canWrite(context)) return
        val (where, args) = snapshot.guard()
        val values = ContentValues(2).apply { put("read", 1); put("seen", 1) }
        runCatching {
            context.contentResolver.update(
                ProviderMessageIdentity.uri(snapshot.isMms, id),
                values, "_id = ? AND ($where) AND (read IS NULL OR read != 1 OR seen IS NULL OR seen != 1)",
                arrayOf(id.toString(), *args)
            )
        }
        // When unavailable, keep Room authoritative rather than roll back the user's action.
    }
}
