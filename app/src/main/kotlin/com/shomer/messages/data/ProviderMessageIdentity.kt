package com.shomer.messages.data

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.Telephony
import java.nio.ByteBuffer
import java.security.MessageDigest

/** A provider row ID is a locator, not a stable identity. Never act on the locator alone. */
internal object ProviderMessageIdentity {
    private val sms = arrayOf("date", "date_sent", "address", "body", "type", "sub_id")
    private val mms = arrayOf("date", "date_sent", "m_type", "tr_id", "ct_l", "sub_id", "m_id", "msg_box")

    data class Snapshot(val id: Long, val isMms: Boolean, val cells: Map<String, String?>) {
        val isIncoming get() = cells[if (isMms) "msg_box" else "type"] == "1"
        val line get() = cells["sub_id"]?.toIntOrNull() ?: -1
        val carrierId get() = cells["m_id"]?.trim()?.takeIf { it.isNotEmpty() }
        val canDelete get() = cells["date"]?.toLongOrNull()?.let { it > 0 } == true &&
            if (isMms) !cells["tr_id"].isNullOrBlank() || !cells["ct_l"].isNullOrBlank() ||
                (isIncoming && carrierId != null)
            else !cells["address"].isNullOrBlank() && cells.containsKey("body") && cells["type"]?.toIntOrNull()?.let { it in 1..6 } == true

        // Outgoing box changes and an MMSC-assigned ID after handoff are not a new message.
        val fingerprint get() = digest(
            (if (isMms) "mms" else "sms"), id.toString(), if (isIncoming) "in" else "out",
            *cells.entries.filter { (key, _) ->
                key != "type" && key != "msg_box" && (key != "m_id" || isIncoming)
            }.sortedBy { it.key }.flatMap { listOf(it.key, it.value) }.toTypedArray()
        )
        fun guard(): Pair<String, Array<String>> = cells.entries
            .joinToString(" AND ") { (key, value) -> if (value == null) "$key IS NULL" else "$key = ?" } to
            cells.values.filterNotNull().toTypedArray()

        fun matchesVerified(expected: String?, expectedMine: Boolean) =
            canDelete && isIncoming != expectedMine && expected != null && fingerprint == expected
    }

    fun uri(isMms: Boolean, id: Long): Uri = ContentUris.withAppendedId(
        if (isMms) Telephony.Mms.CONTENT_URI else Telephony.Sms.CONTENT_URI, id
    )

    fun read(context: Context, isMms: Boolean, id: Long): Snapshot? =
        try { readForImport(context, isMms, id) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { null }

    /** Full scans distinguish an unreadable provider from a row removed during the scan. */
    internal fun readForImport(context: Context, isMms: Boolean, id: Long): Snapshot? {
        if (id <= 0) return null
        fun query(columns: Array<String>): Snapshot? {
            val cursor = context.contentResolver.query(uri(isMms, id), columns, null, null, null)
                ?: error("Phone store returned no row cursor")
            return cursor.use {
                if (!it.moveToFirst()) null
                else Snapshot(id, isMms, columns.mapIndexed { index, key -> key to it.getString(index) }.toMap())
            }
        }
        val columns = if (isMms) mms else sms
        return try { query(columns) } catch (_: IllegalArgumentException) {
            query(columns.filterNot { it == "sub_id" || it == "date_sent" }.toTypedArray())
        }
    }

    /** The locator, stable message identity and mutable read flags are taken from one row.
     *  READ/SEEN are deliberately not included in the identity fingerprint or mutation guard. */
    internal data class ImportRow(val identity: Snapshot, val read: Boolean, val seen: Boolean?)

    internal fun readMmsForImport(context: Context, id: Long): ImportRow? =
        readWithFlags(context, true, id)

    internal fun readSmsForImport(context: Context, id: Long): ImportRow? =
        readWithFlags(context, false, id)

    private fun readWithFlags(context: Context, isMms: Boolean, id: Long): ImportRow? {
        if (id <= 0) return null
        fun query(keys: Array<String>, includeSeen: Boolean): ImportRow? {
            val flags = if (includeSeen) arrayOf("_id", "read", "seen") else arrayOf("_id", "read")
            val cursor = context.contentResolver.query(uri(isMms, id), flags + keys, null, null, null)
                ?: error("Phone store returned no message cursor")
            return cursor.use {
                if (!it.moveToFirst() || it.isNull(0) || it.getLong(0) != id) return@use null
                val identity = Snapshot(id, isMms, keys.mapIndexed { i, key ->
                    key to it.getString(flags.size + i)
                }.toMap())
                ImportRow(identity, !it.isNull(1) && it.getInt(1) != 0,
                    if (includeSeen && !it.isNull(2)) it.getInt(2) != 0 else null)
            }
        }
        val schema = if (isMms) mms else sms
        val legacy = schema.filterNot { it == "sub_id" || it == "date_sent" }.toTypedArray()
        return try {
            query(schema, includeSeen = true)
        } catch (_: IllegalArgumentException) {
            // Some OEM providers omit SEEN, subscription or sent-time columns.
            // Keep all identity fields whenever only SEEN is unsupported.
            try { query(schema, includeSeen = false) }
            catch (_: IllegalArgumentException) {
                try { query(legacy, includeSeen = true) }
                catch (_: IllegalArgumentException) { query(legacy, includeSeen = false) }
            }
        }
    }

    /** Return SEEN only when the provider row still identifies this backup record. */
    fun backupSeen(context: Context, messages: List<MessageEntity>): Map<Long, Boolean> {
        val verified = messages.filter { it.telephonyId != null && it.providerFingerprint != null }
        val result = HashMap<Long, Boolean>()
        for (mmsKind in listOf(false, true)) {
            val indexed = verified.filter { it.telephonyIsMms == mmsKind }.groupBy { it.telephonyId!! }
            if (indexed.isEmpty()) continue
            val uri = if (mmsKind) Telephony.Mms.CONTENT_URI else Telephony.Sms.CONTENT_URI
            val columns = if (mmsKind) mms else sms
            fun query(keys: Array<String>) {
                val args = indexed.keys.map(Long::toString).toTypedArray()
                val placeholders = args.joinToString(",") { "?" }
                context.contentResolver.query(uri, arrayOf("_id", "seen", *keys),
                    "_id IN ($placeholders)", args, null)?.use { cursor ->
                    while (cursor.moveToNext()) {
                        if (cursor.isNull(1)) continue
                        val id = cursor.getLong(0)
                        val candidates = indexed[id] ?: continue
                        val row = Snapshot(id, mmsKind, keys.mapIndexed { i, k -> k to cursor.getString(i + 2) }.toMap())
                        val seen = cursor.getInt(1) != 0
                        for (message in candidates) {
                            if (row.matchesVerified(message.providerFingerprint, message.isMine)) result[message.id] = seen
                        }
                    }
                }
            }
            try {
                query(columns)
            } catch (_: IllegalArgumentException) {
                runCatching { query(columns.filterNot { it == "sub_id" || it == "date_sent" }.toTypedArray()) }
            } catch (_: Exception) {
                // Old/OEM providers can omit SEEN. The archive still preserves READ.
            }
        }
        return result
    }

    fun digest(vararg components: String?): String = digestBytes(components.map { it?.toByteArray(Charsets.UTF_8) })

    fun incomingSmsDigest(subId: Int, format: String?, pdus: Array<*>?): String? {
        if (subId < 0 || pdus == null || pdus.size !in 1..255) return null
        val parts = pdus.map { (it as? ByteArray)?.takeIf { pdu -> pdu.size in 1..4096 } ?: return null }
        return digestBytes(listOf("sms-pdu".toByteArray(), subId.toString().toByteArray(),
            format?.toByteArray(Charsets.UTF_8)) + parts)
    }

    private fun digestBytes(components: List<ByteArray?>): String {
        val sha = MessageDigest.getInstance("SHA-256")
        for (component in components) {
            sha.update(ByteBuffer.allocate(4).putInt(component?.size ?: -1).array())
            component?.let { sha.update(it) }
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }
}
