package com.shomer.messages.ui

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

/**
 * Edits a local date and clock fields without normalizing them through a time zone.
 * Resolve to an instant only when previewing/confirming, including DST gaps and folds.
 * Uses Calendar rather than java.time for API 23 compatibility.
 */
internal class ScheduleWallTime private constructor(
    private val wall: GregorianCalendar,
    private val zone: TimeZone
) {
    val localFieldsAsUtc: Long get() = wall.timeInMillis
    val year: Int get() = wall.get(Calendar.YEAR)
    val day: Int get() = wall.get(Calendar.DAY_OF_MONTH)
    val hour: Int get() = wall.get(Calendar.HOUR_OF_DAY)
    val minute: Int get() = wall.get(Calendar.MINUTE)

    fun shiftDate(field: Int, delta: Int) {
        require(field == Calendar.YEAR || field == Calendar.MONTH || field == Calendar.DAY_OF_MONTH)
        val previous = wall.timeInMillis
        wall.add(field, delta)
        if (wall.get(Calendar.ERA) != GregorianCalendar.AD || year > 9999) wall.timeInMillis = previous
    }

    fun shiftHour(delta: Int) = wall.set(Calendar.HOUR_OF_DAY, wrap(hour + delta, 24))
    fun shiftMinute(delta: Int) = wall.set(Calendar.MINUTE, wrap(minute + delta, 60))
    fun toggleMeridiem() = shiftHour(12)

    /**
     * For each offset that could apply near this wall clock time, try it and
     * confirm that converting the result back uses the same offset. A skipped
     * minute has no candidate; an autumn repeated minute can have two.
     */
    fun instants(): List<Long> {
        val local = localFieldsAsUtc
        val offsets = (-8..8).mapTo(mutableSetOf()) { zone.getOffset(local + it * SIX_HOURS) }
        return offsets.mapNotNull { offset ->
            (local - offset).takeIf { zone.getOffset(it) == offset }
        }.sorted()
    }

    companion object {
        private const val SIX_HOURS = 21_600_000L
        private val utc = TimeZone.getTimeZone("UTC")
        private fun wrap(value: Int, period: Int) = ((value % period) + period) % period

        fun seed(now: Long, zone: TimeZone, todayOnly: Boolean): ScheduleWallTime {
            val localNow = GregorianCalendar(zone).apply { timeInMillis = now }
            val suggested = GregorianCalendar(zone).apply { timeInMillis = now + 30 * 60_000L }
            val sameDate = suggested.get(Calendar.YEAR) == localNow.get(Calendar.YEAR) &&
                suggested.get(Calendar.DAY_OF_YEAR) == localNow.get(Calendar.DAY_OF_YEAR)
            val capAtMidnight = todayOnly && !sameDate
            val date = if (capAtMidnight) localNow else suggested
            val wall = GregorianCalendar(utc).apply {
                clear()
                set(date.get(Calendar.YEAR), date.get(Calendar.MONTH), date.get(Calendar.DAY_OF_MONTH),
                    if (capAtMidnight) 23 else suggested.get(Calendar.HOUR_OF_DAY),
                    if (capAtMidnight) 59 else suggested.get(Calendar.MINUTE), 0)
            }
            return ScheduleWallTime(wall, zone)
        }
    }
}
