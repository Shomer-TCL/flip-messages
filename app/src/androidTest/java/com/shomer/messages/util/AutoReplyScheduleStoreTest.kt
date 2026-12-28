package com.shomer.messages.util

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

/** Android's actual org.json implementation is used, rather than JVM Android stubs. */
class AutoReplyScheduleStoreTest {
    @Test fun legacyDailyAndWeeklyRoundTripAndUnknownRowsArePreserved() {
        val raw = """[{"s":"10:00","e":"14:00","m":"daily"},{"unknown":"keep"},{"s":"22:00","e":"06:00","m":"weekly","d":[1,6]}]"""
        val snapshot = AutoReplyScheduleStore.read(raw)
        assertEquals(1, snapshot.unreadable)
        assertEquals(listOf(0, 2), snapshot.entries.map { it.index })
        assertEquals(AutoReplyRepeat.DAILY, snapshot.entries[0].schedule.repeat)
        assertEquals(setOf(1, 6), snapshot.entries[1].schedule.days)
        val edited = snapshot.replace(2, snapshot.entries[1].schedule.copy(message = "new"))!!
        assertEquals("keep", JSONArray(edited).getJSONObject(1).getString("unknown"))
        assertEquals("new", AutoReplyScheduleStore.read(edited).entries[1].schedule.message)
        val deleted = snapshot.replace(0, null)!!
        assertEquals("keep", JSONArray(deleted).getJSONObject(0).getString("unknown"))
        assertNull(snapshot.replace(1, null))
    }

    @Test fun newRecurrencesRoundTripAndCannotWidenToDailyInLegacyReaders() {
        val once = AutoReplySchedule(1380, 60, AutoReplyRepeat.ONCE, "away", date = AutoReplyDate(2026, 12, 31))
        val monthly = AutoReplySchedule(600, 900, AutoReplyRepeat.MONTHLY, "monthly", monthlyDay = AutoReplySchedule.LAST_DAY)
        val first = AutoReplyScheduleStore.read("[]").replace(null, once)!!
        val second = AutoReplyScheduleStore.read(first).replace(null, monthly)!!
        val arr = JSONArray(second)
        assertEquals(0, arr.getJSONObject(0).getJSONArray("d").length())
        assertEquals(0, arr.getJSONObject(1).getJSONArray("d").length())
        assertEquals("once", arr.getJSONObject(0).getString("r"))
        assertEquals("monthly", arr.getJSONObject(1).getString("r"))
        assertEquals(listOf(once, monthly), AutoReplyScheduleStore.read(second).entries.map { it.schedule })
    }

    @Test fun unknownOrIncompatibleRestrictionsArePreservedButNeverExecuted() {
        val raw = """[{"s":"10:00","e":"12:00","m":"x","date":"2026-12-28"},{"s":"10:00","e":"12:00","m":"x","r":"once","d":[],"date":"2026-12-28","monthDay":28},{"s":"10:00","e":"12:00","m":"x","zone":"UTC"},{"s":"10:00","e":"12:00","m":"ok"}]"""
        val snapshot = AutoReplyScheduleStore.read(raw)
        assertEquals(3, snapshot.unreadable)
        assertEquals(3, snapshot.entries.single().index)
        val edited = snapshot.replace(3, snapshot.entries.single().schedule.copy(message = "updated"))!!
        assertEquals("UTC", JSONArray(edited).getJSONObject(2).getString("zone"))
        assertEquals(3, AutoReplyScheduleStore.read(edited).unreadable)
    }

    @Test fun malformedAndLocalizedLegacyRowsAreHandledWithoutBroadening() {
        val raw = """[{"s":"١٠:٠٠","e":"١١:٠٠","m":"legacy"},{"s":"10:00","e":"14:00","m":"x","d":[]},{"s":"10:00","e":"14:00","m":"x","d":[1.5]},{"s":"10:00","e":"14:00","m":"x","r":"unknown"},{"s":"10:00","e":"14:00","m":"x","r":"once","d":[],"date":"2026-02-29"},{"s":"10:00","e":"14:00","m":"x","r":"monthly","d":[],"monthDay":32}]"""
        val snapshot = AutoReplyScheduleStore.read(raw)
        assertEquals(5, snapshot.unreadable)
        val legacy = snapshot.entries.single().schedule
        assertEquals(600, legacy.startMin)
        val saved = snapshot.replace(0, legacy)!!
        assertEquals("10:00", JSONArray(saved).getJSONObject(0).getString("s"))
        assertEquals(5, AutoReplyScheduleStore.read(saved).unreadable)
        val broken = AutoReplyScheduleStore.read("not valid JSON")
        assertFalse(broken.validDocument)
        assertNull(broken.replace(null, legacy))
    }
}
