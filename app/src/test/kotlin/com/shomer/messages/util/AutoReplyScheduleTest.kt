package com.shomer.messages.util

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test

class AutoReplyScheduleTest {
    private fun date(year: Int, month: Int, day: Int) = AutoReplyDate(year, month, day)

    @Test fun dailyPreservesInclusiveEndAndEqualTimesMeanOneMinute() {
        val daily = AutoReplySchedule(600, 840, AutoReplyRepeat.DAILY, "away")
        val day = date(2026, 12, 27)
        assertFalse(daily.isActive(day, 599))
        assertTrue(daily.isActive(day, 600))
        assertTrue(daily.isActive(day, 840))
        assertFalse(daily.isActive(day, 841))
        val oneMinute = daily.copy(endMin = 600)
        assertTrue(oneMinute.isActive(day, 600))
        assertFalse(oneMinute.isActive(day, 601))
    }

    @Test fun selectedDaysAndLegacyWindowAgreeAtEveryMinuteAcrossWeek() {
        val monday = date(2026, 12, 28)
        val days = setOf(1, 4, 6)
        for ((start, end) in listOf(600 to 840, 1320 to 360, 600 to 600)) {
            val weekly = AutoReplySchedule(start, end, AutoReplyRepeat.WEEKLY, "away", days = days)
            for (offset in 0..6) {
                val today = monday.shiftDay(offset)
                for (minute in 0..1439) {
                    assertEquals(AutoReplyWindow.isActive(start, end, days, today.weekday(), minute),
                        weekly.isActive(today, minute))
                }
            }
        }
        val weekly = AutoReplySchedule(1320, 360, AutoReplyRepeat.WEEKLY, "away", days = setOf(1))
        assertTrue(weekly.isActive(monday.shiftDay(1), 360))
        assertFalse(weekly.isActive(monday, 240))
        assertFalse(weekly.isActive(monday.shiftDay(1), 361))
    }

    @Test fun onceUsesExactDateAndOvernightMayCrossYear() {
        val chosen = date(2026, 12, 31)
        val once = AutoReplySchedule(1380, 60, AutoReplyRepeat.ONCE, "away", date = chosen)
        assertFalse(once.isActive(chosen.shiftDay(-1), 1439))
        assertTrue(once.isActive(chosen, 1380))
        assertTrue(once.isActive(date(2027, 1, 1), 60))
        assertFalse(once.hasEnded(date(2027, 1, 1), 60))
        assertTrue(once.hasEnded(date(2027, 1, 1), 61))
        assertFalse(once.isActive(date(2027, 1, 1), 61))
        assertFalse(once.isActive(date(2027, 12, 31), 1380))
        assertFalse(once.isActive(chosen.shiftDay(7), 1380))
    }

    @Test fun monthlySkipsInvalidDatesAndLastDayFollowsLeapYears() {
        val thirtyOne = AutoReplySchedule(1320, 120, AutoReplyRepeat.MONTHLY, "away", monthlyDay = 31)
        assertTrue(thirtyOne.isActive(date(2026, 1, 31), 1400))
        assertTrue(thirtyOne.isActive(date(2026, 2, 1), 120))
        assertFalse(thirtyOne.isActive(date(2026, 2, 28), 1400))
        assertFalse(thirtyOne.isActive(date(2026, 3, 1), 120))
        assertFalse(thirtyOne.isActive(date(2026, 4, 30), 1400))
        val last = thirtyOne.copy(monthlyDay = AutoReplySchedule.LAST_DAY)
        assertTrue(last.isActive(date(2026, 2, 28), 1400))
        assertTrue(last.isActive(date(2028, 2, 29), 1400))
        assertFalse(last.isActive(date(2028, 2, 28), 1400))
        assertTrue(last.isActive(date(2028, 3, 1), 120))
        assertFalse(last.isActive(date(2028, 3, 1), 121))
    }

    @Test fun selectionDraftOnlyPersistsTheChosenRecurrenceAndRejectsBadChoices() {
        val today = date(2026, 12, 27)
        val draft = AutoReplyScheduleDraft.from(null, today)
        assertNull(draft.toSchedule())
        draft.message = "away"
        draft.repeat = AutoReplyRepeat.WEEKLY
        draft.days = emptySet()
        assertNull(draft.toSchedule())
        draft.days = setOf(0, 2)
        assertEquals(setOf(0, 2), draft.toSchedule()!!.days)
        draft.repeat = AutoReplyRepeat.ONCE
        val once = draft.toSchedule()!!
        assertEquals(today, once.date)
        assertTrue(once.days.isEmpty())
        assertNull(once.monthlyDay)
        draft.repeat = AutoReplyRepeat.MONTHLY
        draft.monthlyDay = 32
        assertNull(draft.toSchedule())
        draft.monthlyDay = 31
        val monthly = draft.toSchedule()!!
        assertNull(monthly.date)
        assertTrue(monthly.days.isEmpty())
        assertEquals(31, monthly.monthlyDay)
        draft.repeat = AutoReplyRepeat.DAILY
        assertEquals(AutoReplyRepeat.DAILY, draft.toSchedule()!!.repeat)
    }

    @Test fun dateStepperClampsAndParsesWithoutRollingInvalidDate() {
        assertEquals(date(2025, 2, 28), date(2024, 2, 29).shiftYear(1))
        assertEquals(date(2026, 2, 28), date(2026, 1, 31).shiftMonth(1))
        assertEquals(date(2027, 1, 1), date(2026, 12, 31).shiftDay(1))
        assertEquals(1, date(2026, 12, 28).weekday())
        assertEquals("2026-12-28", AutoReplyDate.encode(date(2026, 12, 28)))
        assertNull(AutoReplyDate.parse("2026-02-29"))
        assertNull(AutoReplyDate.parse("2026-2-01"))
        assertEquals(date(2028, 2, 29), AutoReplyDate.parse("2028-02-29"))
    }

    @Test fun actualLocalClockDoesNotRunSkippedDstMinutesAndFoldsRepeatLocalTime() {
        fun utc(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
            GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
                clear()
                set(year, month - 1, day, hour, minute)
            }.timeInMillis
        val zone = TimeZone.getTimeZone("America/New_York")
        val skipped = AutoReplySchedule(120, 179, AutoReplyRepeat.DAILY, "away")
        for (minute in 55..59) assertFalse(skipped.isActive(
            AutoReplyDate.localCalendar(utc(2026, 3, 8, 6, minute), zone)))
        for (minute in 0..5) assertFalse(skipped.isActive(
            AutoReplyDate.localCalendar(utc(2026, 3, 8, 7, minute), zone)))
        val fold = AutoReplySchedule(90, 90, AutoReplyRepeat.ONCE, "away", date = date(2026, 11, 1))
        assertTrue(fold.isActive(AutoReplyDate.localCalendar(utc(2026, 11, 1, 5, 30), zone)))
        assertTrue(fold.isActive(AutoReplyDate.localCalendar(utc(2026, 11, 1, 6, 30), zone)))
        val localDate = AutoReplySchedule(0, 1439, AutoReplyRepeat.ONCE, "away", date = date(2026, 12, 28))
        val instant = utc(2026, 12, 28, 1, 0)
        assertFalse(localDate.isActive(AutoReplyDate.localCalendar(instant, zone)))
        assertTrue(localDate.isActive(AutoReplyDate.localCalendar(instant, TimeZone.getTimeZone("UTC"))))
    }
}
