package com.shomer.messages.util

/** Pure admission rule. Durable receipt is written by AutoReply only after a
 *  queue insertion; undecided/failed attempts leave a source fence. */
internal object AutoReplyLedger {
    data class Entry(val once: Boolean = false, val last: Long = 0,
                     val pending: AutoReplyDispatchGate.Fence? = null,
                     val source: String? = null)
    fun permits(current: Collection<Entry>, others: Collection<Entry>, token: String,
                now: Long, once: Boolean, interval: Long): Boolean {
        val floor = AutoReply.LOOP_WINDOW_MS
        fun denied(entry: Entry, cooldown: Long) =
            entry.source == token ||
                !AutoReplyDispatchGate.permitted(entry.pending, token, now, cooldown) ||
                AutoReplyDispatchGate.withinCooldown(entry.last, now, cooldown)
        // Only the selected channel consumes once/interval quota. Both channels
        // participate in the anti-loop floor and source-deduplication.
        return current.none {
            (once && it.once) || denied(it, if (once) floor else interval.coerceAtLeast(floor))
        } && others.none { denied(it, floor) }
    }
}
