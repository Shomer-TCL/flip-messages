package com.shomer.messages.data

/** Internal pending-message marker. New rows contain only this marker;
 * exact carrier location/transaction/SIM live in provider and private queue.
 * encode/decode remain for old backups and private migrated locator bytes.
 * An archived marker is never authorization to reconstruct a carrier transfer.
 */
object MmsStub {
    private const val MARK = "\u0001nova-mms-stub\u0001"
    private const val SEP = "\u0001"

    fun encode(location: String, transactionId: String, subId: Int): String =
        MARK + location + SEP + transactionId + SEP + subId.toString()

    fun pendingBody(): String = MARK

    fun isStub(body: String): Boolean = body.startsWith(MARK)

    data class Info(val location: String, val transactionId: String, val subId: Int)

    fun decode(body: String): Info? {
        if (!isStub(body)) return null
        val parts = body.removePrefix(MARK).split(SEP)
        if (parts.size < 3) return null
        return Info(parts[0], parts[1], parts[2].toIntOrNull() ?: -1)
    }
}

/** User-facing state only; carrier location and transaction remain in the
 * exact provider row/private queue, never in newly generated message text. */
object MmsTransferState {
    const val NONE = 0
    const val QUEUED = 1
    const val DOWNLOADING = 2
    const val PROCESSING = 3
    const val RETRY = 4
    const val WAIT_SIM = 5
}
