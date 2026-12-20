package com.shomer.messages.util

internal object AutoReplyWindow {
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
