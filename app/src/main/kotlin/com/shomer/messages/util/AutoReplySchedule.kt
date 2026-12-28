package com.shomer.messages.util

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal enum class AutoReplyRepeat { DAILY, WEEKLY, ONCE, MONTHLY }

/** Calendar date, not an instant. A recurring window follows the phone's
 * current local zone, just as legacy daily/weekly windows always did. */
internal data class AutoReplyDate(val year: Int, val month: Int, val day: Int) : Comparable<AutoReplyDate> {
    init {
        require(year in 1..9999 && month in 1..12 && day in 1..daysInMonth(year, month))
    }

    private fun utcCalendar(): GregorianCalendar = GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
        gregorianChange = Date(Long.MIN_VALUE)
        clear()
        set(year, month - 1, day, 12, 0, 0)
    }

    fun weekday(): Int = utcCalendar().get(Calendar.DAY_OF_WEEK) - 1
    fun asUtcMillis(): Long = utcCalendar().timeInMillis

    private fun shift(field: Int, amount: Int): AutoReplyDate {
        val c = utcCalendar().apply { add(field, amount) }
        return if (c.get(Calendar.ERA) == GregorianCalendar.AD && c.get(Calendar.YEAR) in 1..9999)
            from(c) else this
    }

    fun shiftYear(amount: Int): AutoReplyDate = shift(Calendar.YEAR, amount)
    fun shiftMonth(amount: Int): AutoReplyDate = shift(Calendar.MONTH, amount)
    fun shiftDay(amount: Int): AutoReplyDate = shift(Calendar.DAY_OF_MONTH, amount)

    override fun compareTo(other: AutoReplyDate): Int = when {
        year != other.year -> year.compareTo(other.year)
        month != other.month -> month.compareTo(other.month)
        else -> day.compareTo(other.day)
    }

    companion object {
        fun localCalendar(now: Long = System.currentTimeMillis(), zone: TimeZone = TimeZone.getDefault()): Calendar =
            GregorianCalendar(zone, Locale.ROOT).apply { timeInMillis = now }

        fun from(c: Calendar): AutoReplyDate =
            AutoReplyDate(c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))

        fun daysInMonth(year: Int, month: Int): Int = when (month) {
            2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
            4, 6, 9, 11 -> 30
            else -> 31
        }

        fun parse(text: String): AutoReplyDate? = runCatching {
            require(text.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")))
            val fields = text.split('-')
            AutoReplyDate(fields[0].toInt(), fields[1].toInt(), fields[2].toInt())
        }.getOrNull()

        fun encode(date: AutoReplyDate): String =
            String.format(java.util.Locale.ROOT, "%04d-%02d-%02d", date.year, date.month, date.day)
    }
}

/** End minute is inclusive (legacy compatibility). If start equals end, that
 * one minute is active. An overnight window belongs to its starting date. */
internal data class AutoReplySchedule(
    val startMin: Int,
    val endMin: Int,
    val repeat: AutoReplyRepeat,
    val message: String,
    val days: Set<Int> = emptySet(),
    val date: AutoReplyDate? = null,
    val monthlyDay: Int? = null
) {
    init {
        require(startMin in 0..1439 && endMin in 0..1439 && message.isNotBlank())
        require(when (repeat) {
            AutoReplyRepeat.DAILY -> days.isEmpty() && date == null && monthlyDay == null
            AutoReplyRepeat.WEEKLY -> days.isNotEmpty() && days.all { it in 0..6 } && date == null && monthlyDay == null
            AutoReplyRepeat.ONCE -> days.isEmpty() && date != null && monthlyDay == null
            AutoReplyRepeat.MONTHLY -> days.isEmpty() && date == null &&
                monthlyDay != null && (monthlyDay == LAST_DAY || monthlyDay in 1..31)
        })
    }

    fun isActive(today: AutoReplyDate, minute: Int): Boolean {
        val offset = AutoReplyWindow.startDayOffset(startMin, endMin, minute) ?: return false
        val anchor = today.shiftDay(offset)
        if (offset < 0 && anchor == today) return false
        return when (repeat) {
            AutoReplyRepeat.DAILY -> true
            AutoReplyRepeat.WEEKLY -> anchor.weekday() in days
            AutoReplyRepeat.ONCE -> anchor == date
            AutoReplyRepeat.MONTHLY -> anchor.day == if (monthlyDay == LAST_DAY)
                AutoReplyDate.daysInMonth(anchor.year, anchor.month) else monthlyDay
        }
    }

    fun isActive(now: Calendar): Boolean =
        isActive(AutoReplyDate.from(now), now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE))

    /** An expired one-time window may remain in the manager, but is never
     * active again just because a new month or week starts. */
    fun hasEnded(today: AutoReplyDate, minute: Int): Boolean {
        val selected = date ?: return false
        val last = if (startMin > endMin) selected.shiftDay(1) else selected
        return today > last || (today == last && minute > endMin)
    }

    companion object { const val LAST_DAY = -1 }
}

/** Editable selection state. Changing recurrence keeps the draft's other
 * choices until Save; only the selected recurrence's fields are persisted. */
internal data class AutoReplyScheduleDraft(
    var startMin: Int,
    var endMin: Int,
    var repeat: AutoReplyRepeat,
    var message: String,
    var days: Set<Int>,
    var date: AutoReplyDate,
    var monthlyDay: Int
) {
    fun toSchedule(): AutoReplySchedule? = runCatching {
        AutoReplySchedule(startMin, endMin, repeat, message.trim(),
            if (repeat == AutoReplyRepeat.WEEKLY) days else emptySet(),
            if (repeat == AutoReplyRepeat.ONCE) date else null,
            if (repeat == AutoReplyRepeat.MONTHLY) monthlyDay else null)
    }.getOrNull()

    companion object {
        fun from(schedule: AutoReplySchedule?, today: AutoReplyDate): AutoReplyScheduleDraft =
            AutoReplyScheduleDraft(schedule?.startMin ?: 10 * 60, schedule?.endMin ?: 14 * 60,
                schedule?.repeat ?: AutoReplyRepeat.DAILY, schedule?.message.orEmpty(),
                schedule?.days?.takeIf { it.isNotEmpty() } ?: setOf(today.weekday()),
                schedule?.date ?: today, schedule?.monthlyDay ?: today.day)
    }
}
