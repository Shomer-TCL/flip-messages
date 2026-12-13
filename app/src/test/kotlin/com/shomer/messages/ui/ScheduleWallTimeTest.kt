package com.shomer.messages.ui

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test

class ScheduleWallTimeTest {
    private val ny = TimeZone.getTimeZone("America/New_York")
    private fun time(zone: TimeZone, y: Int, mo: Int, day: Int, h: Int, m: Int): Long =
        GregorianCalendar(zone).apply { clear(); set(y, mo - 1, day, h, m) }.timeInMillis
    private fun ny(y: Int, mo: Int, day: Int, h: Int, m: Int) = time(ny, y, mo, day, h, m)
    private fun utc(y: Int, mo: Int, day: Int, h: Int, m: Int) =
        time(TimeZone.getTimeZone("UTC"), y, mo, day, h, m)

    @Test fun lateTodayNeverSeedsTomorrow() {
        val now = ny(2026, 12, 31, 23, 45)
        val today = ScheduleWallTime.seed(now, ny, todayOnly = true)
        assertEquals(utc(2026, 12, 31, 23, 59), today.localFieldsAsUtc)
        assertEquals(listOf(ny(2026, 12, 31, 23, 59)), today.instants())

        val unrestricted = ScheduleWallTime.seed(now, ny, todayOnly = false)
        assertEquals(utc(2027, 1, 1, 0, 15), unrestricted.localFieldsAsUtc)
    }

    @Test fun allTimeRowsWrapWithoutChangingDateOrOtherFields() {
        val selected = ScheduleWallTime.seed(ny(2026, 12, 31, 23, 45), ny, todayOnly = true)
        selected.shiftHour(1)
        assertEquals(utc(2026, 12, 31, 0, 59), selected.localFieldsAsUtc)
        selected.shiftMinute(1)
        assertEquals(utc(2026, 12, 31, 0, 0), selected.localFieldsAsUtc)
        selected.toggleMeridiem()
        assertEquals(utc(2026, 12, 31, 12, 0), selected.localFieldsAsUtc)
        selected.toggleMeridiem()
        selected.shiftMinute(-1)
        selected.shiftHour(-1)
        assertEquals(utc(2026, 12, 31, 23, 59), selected.localFieldsAsUtc)
    }

    @Test fun monthAndYearClampWithExplicitDayChanges() {
        val selected = ScheduleWallTime.seed(ny(2028, 1, 31, 10, 0), ny, todayOnly = true)
        selected.shiftDate(Calendar.MONTH, 1)
        assertEquals(utc(2028, 2, 29, 10, 30), selected.localFieldsAsUtc)
        selected.shiftDate(Calendar.YEAR, 1)
        assertEquals(utc(2029, 2, 28, 10, 30), selected.localFieldsAsUtc)
        selected.shiftDate(Calendar.DAY_OF_MONTH, 1)
        assertEquals(utc(2029, 3, 1, 10, 30), selected.localFieldsAsUtc)
    }

    @Test fun springGapIsNotSilentlyMovedAndAutumnFoldOffersRealInstants() {
        val spring = ScheduleWallTime.seed(ny(2026, 3, 8, 1, 0), ny, todayOnly = true)
        spring.shiftHour(1)
        assertEquals(utc(2026, 3, 8, 2, 30), spring.localFieldsAsUtc)
        assertTrue(spring.instants().isEmpty())
        spring.shiftHour(1)
        assertEquals(listOf(utc(2026, 3, 8, 7, 30)), spring.instants())

        val fall = ScheduleWallTime.seed(ny(2026, 11, 1, 0, 0), ny, todayOnly = true)
        fall.shiftHour(1)
        assertEquals(listOf(utc(2026, 11, 1, 5, 30), utc(2026, 11, 1, 6, 30)), fall.instants())
        val nowBetweenDuplicates = utc(2026, 11, 1, 6, 0)
        assertEquals(utc(2026, 11, 1, 6, 30), fall.instants().first { it > nowBetweenDuplicates })
    }

    @Test fun nonHourClockChangeStillDetectsInvalidWallTime() {
        val zone = TimeZone.getTimeZone("Australia/Lord_Howe")
        val selected = ScheduleWallTime.seed(time(zone, 2026, 10, 4, 0, 40), zone, todayOnly = true)
        selected.shiftHour(1)
        assertEquals(utc(2026, 10, 4, 2, 10), selected.localFieldsAsUtc)
        assertTrue(selected.instants().isEmpty())
    }
}
