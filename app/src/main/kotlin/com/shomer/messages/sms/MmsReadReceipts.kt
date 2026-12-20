package com.shomer.messages.sms

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.BlockedNumberContract
import android.provider.Telephony
import android.telephony.SubscriptionManager
import com.google.android.mms.pdu_alt.EncodedStringValue
import com.google.android.mms.pdu_alt.PduComposer
import com.google.android.mms.pdu_alt.PduHeaders
import com.google.android.mms.pdu_alt.ReadRecInd
import com.shomer.messages.data.MessageEntity
import com.shomer.messages.data.ProviderMessageIdentity
import com.shomer.messages.util.PhoneUtils
import com.shomer.messages.util.Prefs
import java.io.File
import java.security.MessageDigest

internal object MmsReadReceipts {
    internal data class Identity(val providerId: Long, val subId: Int, val date: Long, val messageId: String) {
        fun claimArgs(): Array<String> =
            arrayOf(providerId.toString(), subId.toString(), date.toString(), messageId)
    }

    // Update a single exact inbox RetrieveConf conditional on the carrier request still being pending.
    internal const val CLAIM_WHERE =
        "_id = ? AND sub_id = ? AND date = ? AND m_id = ? AND msg_box = 1 AND m_type = 132 AND rr = 128"

    private const val CLAIM_LIFETIME = 8 * 24 * 3600_000L
    private const val MAX_CLAIMS = 2_048
    private val claimLock = Any()

    internal fun eligibleProviderRow(
        originalSubId: Int, providerSubId: Int, box: Int, type: Int, request: Int,
        date: Long, messageId: String?
    ): Boolean = originalSubId >= 0 && originalSubId == providerSubId && box == 1 &&
        type == 132 && request == 128 && date > 0 && !messageId.isNullOrBlank() &&
        messageId.length <= 512 && messageId.none(Char::isISOControl)

    private fun enabled(context: Context): Boolean = Prefs.get(context).respondReadReports &&
        Telephony.Sms.getDefaultSmsPackage(context) == context.packageName

    private fun exactLine(context: Context, subId: Int): Boolean {
        if (subId < 0) return false
        return try {
            context.getSystemService(SubscriptionManager::class.java)
                ?.getActiveSubscriptionInfo(subId)?.subscriptionId == subId
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun carrierSender(context: Context, providerId: Long): String? {
        val addr = ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, providerId)
            .buildUpon().appendPath("addr").build()
        return context.contentResolver.query(addr, arrayOf("address", "type"), null, null, null)?.use { c ->
            var found: String? = null
            while (c.moveToNext()) {
                if (c.getInt(1) != PduHeaders.FROM) continue
                if (found != null) return@use null
                found = c.getString(0)?.trim()?.takeIf {
                    it.isNotEmpty() && it.length <= 256 && it.none(Char::isISOControl) &&
                        !it.equals("insert-address-token", true)
                } ?: return@use null
            }
            found
        }
    }

    private fun notBlocked(context: Context, address: String, blocked: (String) -> Boolean): Boolean =
        !blocked(address) && (Build.VERSION.SDK_INT < 24 ||
            runCatching { !BlockedNumberContract.isBlocked(context, address) }.getOrDefault(false))

    private fun remainingIdentity(context: Context, m: MessageEntity, id: Long): Identity? =
        context.contentResolver.query(ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, id),
            arrayOf("sub_id", "msg_box", "m_type", "rr", "date", "m_id"), null, null, null)?.use { c ->
            if (!c.moveToFirst() || c.isNull(0)) return@use null
            val sim = c.getInt(0)
            val date = c.getLong(4)
            val mid = c.getString(5)
            if (!eligibleProviderRow(m.subId, sim, c.getInt(1), c.getInt(2), c.getInt(3), date, mid)) return@use null
            Identity(id, sim, date, checkNotNull(mid))
        }

    /** Cover exact provider row and exact carrier identity (e.g. a duplicate inbox row after restart). */
    private fun claimOnce(
        context: Context, identity: Identity, senderKey: String, snapshot: ProviderMessageIdentity.Snapshot
    ): Boolean =
        synchronized(claimLock) {
            val input = listOf(identity.subId.toString(), identity.messageId, senderKey)
                .joinToString("\u0000")
            val key = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
                .joinToString("") { "%02x".format(it) }
            val prefs = context.getSharedPreferences("mms_read_receipt_claims", Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val existing = prefs.all
            if ((existing[key] as? Long)?.let { it > now } == true) return@synchronized false
            val active = existing.filterValues { (it as? Long)?.let { expiry -> expiry > now } == true }
            if (active.size >= MAX_CLAIMS) return@synchronized false
            val edit = prefs.edit()
            for (old in existing.keys - active.keys) edit.remove(old)
            // Fail closed on storage failure. Never undo a claim: we cannot distinguish exception versus handoff.
            if (!edit.putLong(key, now + CLAIM_LIFETIME).commit()) return@synchronized false
            val values = ContentValues(2).apply { put("rr", 129); put("read", 1) }
            val (providerSelection, args) = snapshot.guard()
            context.contentResolver.update(Telephony.Mms.CONTENT_URI, values,
                "$CLAIM_WHERE AND $providerSelection", identity.claimArgs() + args) == 1
        }

    suspend fun submit(
        context: Context, m: MessageEntity, blocked: (String) -> Boolean,
        stillLocallyRead: suspend () -> Boolean
    ) {
        val id = m.telephonyId?.takeIf { it > 0 } ?: return
        if (!m.read || m.isMine || !m.isMms || !m.telephonyIsMms || m.deletedAt != null ||
            m.blockedByKeyword || !enabled(context) || !exactLine(context, m.subId)) return
        val snapshot = ProviderMessageIdentity.read(context, true, id)
            ?.takeIf { it.matchesVerified(m.providerFingerprint, expectedMine = false) } ?: return
        val identity = remainingIdentity(context, m, id) ?: return
        if (snapshot.line != identity.subId || snapshot.cells["m_id"] != identity.messageId ||
            snapshot.cells["date"]?.toLongOrNull() != identity.date) return
        val from = carrierSender(context, id) ?: return
        val senderKey = PhoneUtils.normalize(from).takeIf { it.isNotBlank() } ?: return
        if (PhoneUtils.normalize(m.address) != senderKey || !notBlocked(context, from, blocked)) return
        val ownEcho = context.contentResolver.query(Telephony.Mms.CONTENT_URI, arrayOf("_id"),
            "m_id = ? AND msg_box = 2 AND m_type = 128", arrayOf(identity.messageId), null)
            ?.use { it.moveToFirst() } ?: return
        if (ownEcho) return
        val manager = Sender.managerForOutgoing(context, identity.subId)
        val pdu = ReadRecInd(EncodedStringValue("insert-address-token"), identity.messageId.toByteArray(),
            18, PduHeaders.READ_STATUS_READ, arrayOf(EncodedStringValue(from)))
        val payload = PduComposer(context, pdu).make()?.takeIf { it.isNotEmpty() } ?: return
        val file = File.createTempFile("read_rec_", ".dat", context.cacheDir)
        var attempted = false
        try {
            file.writeBytes(payload)
            if (!stillLocallyRead() || !enabled(context) || !exactLine(context, identity.subId) ||
                carrierSender(context, id) != from || !notBlocked(context, from, blocked) ||
                !claimOnce(context, identity, senderKey, snapshot)) return
            // Recheck authority/line even after claiming. Lost consent or ambiguous handoff means omit, not retry.
            if (!enabled(context) || !exactLine(context, identity.subId) || !stillLocallyRead() ||
                !notBlocked(context, from, blocked)) return
            val uri = Uri.Builder().authority(context.packageName + ".MmsFileProvider").path(file.name)
                .scheme(ContentResolver.SCHEME_CONTENT).build()
            attempted = true
            manager.sendMultimediaMessage(context, uri, null, null, null)
        } finally {
            // The carrier reads the file asynchronously after handoff. Never delete an uncertain transmission now.
            if (!attempted) file.delete()
        }
    }

    internal fun pruneFiles(context: Context) {
        val cutoff = System.currentTimeMillis() - 2 * 24 * 3600_000L
        val cache = context.cacheDir.canonicalFile
        cache.listFiles()?.asSequence()?.filter {
            it.name.matches(Regex("(read_rec_[0-9]+|download\\.[0-9a-f-]{36})\\.dat")) &&
                it.lastModified() in 1L until cutoff &&
                it.isFile && it.canonicalFile.parentFile == cache
        }?.take(128)?.forEach { it.delete() }
    }
}
