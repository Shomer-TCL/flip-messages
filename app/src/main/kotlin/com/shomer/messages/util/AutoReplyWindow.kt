package com.shomer.messages.util

internal object AutoReplyWindow {
    /** Null is intentionally every day; malformed input throws instead of
     *  silently widening a schedule to every day. */
    fun parseDays(raw: String): Set<Int>? {
        val s = raw.trim().lowercase(java.util.Locale.ROOT)
        if (s == "" || s == "all") return null
        if (s == "weekdays") return setOf(1, 2, 3, 4, 5)
        if (s == "weekends") return setOf(0, 6)
        return s.split(",").map {
            val n = it.trim().toIntOrNull()
            require(n != null && n in 0..6)
            n
        }.toSet()
    }

    /** 0 = this date, -1 = previous date, null = outside the window.
     * Preserve the old inclusive-minute rule for all recurrence kinds. */
    fun startDayOffset(start: Int, end: Int, minute: Int): Int? {
        if (start !in 0..1439 || end !in 0..1439 || minute !in 0..1439) return null
        return if (start <= end) {
            if (minute in start..end) 0 else null
        } else when {
            minute >= start -> 0
            minute <= end -> -1
            else -> null
        }
    }

    /** The weekday names the evening on which a cross-midnight window starts. */
    fun isActive(start: Int, end: Int, days: Set<Int>?, day: Int, minute: Int): Boolean {
        val offset = startDayOffset(start, end, minute) ?: return false
        if (day !in 0..6) return false
        return days == null || (day + offset + 7) % 7 in days
    }
}
