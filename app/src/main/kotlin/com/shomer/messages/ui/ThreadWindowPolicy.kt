package com.shomer.messages.ui

internal object ThreadWindowPolicy {
    /** Keep one contiguous slice. Bias eviction away from travel, but never evict the
     * currently focused/visible row just to prefetch a page the reader hasn't reached. */
    fun boundedRange(size: Int, capacity: Int, anchor: Int, towardOlder: Boolean): IntRange {
        require(size >= 0 && capacity > 0)
        if (size <= capacity) return 0 until size
        val preferred = if (towardOlder) 0 else size - capacity
        val start = if (anchor in 0 until size) {
            val margin = (capacity / 4).coerceAtLeast(0)
            val first = (anchor - (capacity - 1 - margin)).coerceIn(0, size - capacity)
            val last = (anchor - margin).coerceIn(first, size - capacity)
            preferred.coerceIn(first, last)
        } else preferred
        return start until start + capacity
    }
}
