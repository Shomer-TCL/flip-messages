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

    /** The weekday names the evening on which a cross-midnight window starts. */
    fun isActive(start: Int, end: Int, days: Set<Int>?, day: Int, minute: Int): Boolean {
        val startDay = if (start <= end) {
            if (minute !in start..end) return false
            day
        } else when {
            minute >= start -> day
            minute <= end -> (day + 6) % 7
            else -> return false
        }
        return days == null || startDay in days
    }
}
