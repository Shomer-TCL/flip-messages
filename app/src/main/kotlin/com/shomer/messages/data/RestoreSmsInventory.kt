package com.shomer.messages.data

/** Telephony READ and SEEN are independent. Older archives know only READ. */
internal data class RestoreReadFlags(val read: Boolean, val seen: Boolean) {
    internal companion object {
        fun archived(read: Boolean, seen: Boolean?) = RestoreReadFlags(read, seen ?: read)
    }
}

/**
 * Reserve exact flag matches first, even if an unmatched archive occurrence
 * comes earlier in order. Keep changed on-device flags untouched. Each native
 * copy covers at most one archive occurrence, and new rows are never fed back
 * into this inventory during the same restore.
 */
internal class RestoreSmsInventory(expected: Map<RestoreSmsKey, IntArray>) {
    private class Bucket(expected: IntArray) {
        val demand = expected.copyOf()
        val stock = IntArray(4)
        var other = 0
    }
    private val buckets = expected.mapValues { Bucket(it.value) }

    private fun index(flags: RestoreReadFlags) = (if (flags.read) 2 else 0) + (if (flags.seen) 1 else 0)

    fun addNative(key: RestoreSmsKey, flags: RestoreReadFlags) {
        val bucket = buckets[key] ?: return
        val i = index(flags)
        if (bucket.stock[i] < bucket.demand[i]) bucket.stock[i]++
        else if (bucket.other < bucket.demand.sum()) bucket.other++
    }

    fun take(key: RestoreSmsKey, flags: RestoreReadFlags): Boolean {
        val bucket = buckets[key] ?: return false
        val i = index(flags)
        if (bucket.stock[i] > 0) {
            bucket.stock[i]--
            return true
        }
        if (bucket.other > 0) {
            bucket.other--
            return true
        }
        return false
    }

    companion object {
        fun count(target: IntArray, flags: RestoreReadFlags) {
            target[(if (flags.read) 2 else 0) + (if (flags.seen) 1 else 0)]++
        }
    }
}

/** Restore-created/previously counted rows are never available as late stock. */
internal class LateSmsRestoreStock {
    private val excluded = HashSet<Long>()

    fun exclude(id: Long) { excluded.add(id) }

    fun newScan() = Scan()

    inner class Scan {
        private val pending = HashMap<Pair<RestoreSmsKey, RestoreReadFlags>, ArrayDeque<Long>>()

        fun offer(id: Long, key: RestoreSmsKey, flags: RestoreReadFlags) {
            if (id !in excluded) pending.getOrPut(key to flags) { ArrayDeque() }.addLast(id)
        }

        fun take(key: RestoreSmsKey, flags: RestoreReadFlags): Boolean {
            val rows = pending[key to flags] ?: return false
            while (rows.isNotEmpty()) {
                if (excluded.add(rows.removeFirst())) return true
            }
            return false
        }
    }
}
