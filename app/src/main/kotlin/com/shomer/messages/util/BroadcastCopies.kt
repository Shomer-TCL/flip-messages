package com.shomer.messages.util

import android.content.Context
import com.shomer.messages.data.ProviderMessageIdentity

/** App-created mirror rows are device-local. An ID, historical date or backup is not proof of ownership. */
object BroadcastCopies {
    private const val MAX_ENTRIES = 2000
    private val fingerprintPattern = Regex("[a-f0-9]{64}")
    private data class Index(val raw: String, val entries: Map<String, Long>)
    @Volatile private var cache: Index? = null

    private fun key(snapshot: ProviderMessageIdentity.Snapshot) =
        (if (snapshot.isMms) "m" else "s") + snapshot.id + ":" + snapshot.fingerprint

    private fun entries(context: Context): Index {
        val raw = Prefs.get(context).broadcastCopyMap
        cache?.takeIf { it.raw == raw }?.let { return it }
        return Index(raw, raw.split(',').mapNotNull { rawEntry ->
            val fields = rawEntry.split(':')
            if (fields.size != 3 || !fields[0].matches(Regex("[ms][1-9][0-9]*")) ||
                !fields[1].matches(fingerprintPattern)) return@mapNotNull null
            val owner = fields[2].toLongOrNull()?.takeIf { it >= 0 } ?: return@mapNotNull null
            "${fields[0]}:${fields[1]}" to owner
        }.toMap()).also { cache = it }
    }

    @Synchronized
    private fun write(context: Context, snapshot: ProviderMessageIdentity.Snapshot, messageId: Long) {
        if (!snapshot.canDelete) return
        val updated = LinkedHashMap(entries(context).entries)
        val k = key(snapshot)
        updated.remove(k)
        updated[k] = messageId
        while (updated.size > MAX_ENTRIES) updated.remove(updated.keys.first())
        val raw = updated.entries.joinToString(",") { "${it.key}:${it.value}" }
        Prefs.get(context).broadcastCopyMap = raw
        cache = Index(raw, updated)
    }

    fun record(context: Context, tid: Long, messageId: Long) {
        val row = ProviderMessageIdentity.read(context, true, tid) ?: return
        if (!row.isIncoming && messageId > 0) write(context, row, messageId)
    }

    fun recordSms(context: Context, rowId: Long, messageId: Long, date: Long) {
        val row = ProviderMessageIdentity.read(context, false, rowId) ?: return
        if (!row.isIncoming && messageId > 0 && row.cells["date"]?.toLongOrNull() == date)
            write(context, row, messageId)
    }

    /** Deliberately local: not searchable as a broadcast owner for delivery reports. */
    internal fun suppress(context: Context, snapshot: ProviderMessageIdentity.Snapshot) = write(context, snapshot, 0)
    internal fun suppressed(context: Context, snapshot: ProviderMessageIdentity.Snapshot) =
        entries(context).entries[key(snapshot)] == 0L

    @Synchronized
    internal fun unsuppress(context: Context, snapshot: ProviderMessageIdentity.Snapshot) {
        val updated = LinkedHashMap(entries(context).entries)
        val k = key(snapshot)
        if (updated[k] != 0L) return
        updated.remove(k)
        val raw = updated.entries.joinToString(",") { "${it.key}:${it.value}" }
        Prefs.get(context).broadcastCopyMap = raw
        cache = Index(raw, updated)
    }

    internal fun messageIdFor(context: Context, snapshot: ProviderMessageIdentity.Snapshot): Long? =
        if (snapshot.isIncoming) null else entries(context).entries[key(snapshot)]?.takeIf { it > 0 }

    fun messageIdFor(context: Context, tid: Long?): Long? =
        tid?.let { ProviderMessageIdentity.read(context, true, it) }?.let { messageIdFor(context, it) }

    /** Older backups contain native IDs from an unknown provider; parse them for compatibility but never import authority. */
    @Suppress("UNUSED_PARAMETER")
    fun restoreMerge(context: Context, backedUp: String) = Unit
}
