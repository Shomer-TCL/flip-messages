package com.shomer.messages.util

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Read legacy s/e/m/d records without rewriting them. Invalid and unknown
 * rows never run or broaden a rule, and editing another row preserves them. */
internal object AutoReplyScheduleStore {
    data class Entry(val index: Int, val schedule: AutoReplySchedule)
    data class Snapshot(val raw: String, val entries: List<Entry>, val unreadable: Int, val validDocument: Boolean) {
        /** Use the exact original index, never a filtered-list index. */
        fun replace(index: Int?, schedule: AutoReplySchedule?): String? = runCatching {
            require(validDocument && (index == null || entries.any { it.index == index }))
            require(index != null || schedule != null)
            val original = JSONArray(raw)
            val out = JSONArray()
            for (i in 0 until original.length()) {
                if (i != index) out.put(original.get(i))
                else if (schedule != null) out.put(encode(schedule))
            }
            if (index == null && schedule != null) out.put(encode(schedule))
            out.toString()
        }.getOrNull()
    }

    fun read(raw: String): Snapshot = try {
        val arr = JSONArray(raw)
        val entries = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let(::decode)?.let { Entry(i, it) }
        }
        Snapshot(raw, entries, arr.length() - entries.size, true)
    } catch (_: Exception) {
        Snapshot(raw, emptyList(), 1, false)
    }

    private fun decode(o: JSONObject): AutoReplySchedule? = runCatching {
        val start = requireNotNull(parseTime(o.opt("s") as? String ?: error("Invalid time")))
        val end = requireNotNull(parseTime(o.opt("e") as? String ?: error("Invalid time")))
        val message = o.opt("m") as? String ?: error("Invalid message")
        val explicit = o.has("r")
        // An unrecognized future field could be a restriction. Preserve the
        // record in storage but do not execute a partly understood rule.
        require(o.keys().asSequence().all { it in setOf("s", "e", "m", "d", "r", "date", "monthDay") })
        val repeat = if (!explicit) {
            if (o.has("d")) AutoReplyRepeat.WEEKLY else AutoReplyRepeat.DAILY
        } else when (o.optString("r")) {
            "daily" -> AutoReplyRepeat.DAILY
            "weekly" -> AutoReplyRepeat.WEEKLY
            "once" -> AutoReplyRepeat.ONCE
            "monthly" -> AutoReplyRepeat.MONTHLY
            else -> error("Unknown recurrence")
        }
        require(repeat == AutoReplyRepeat.ONCE || !o.has("date"))
        require(repeat == AutoReplyRepeat.MONTHLY || !o.has("monthDay"))
        val days = when (repeat) {
            AutoReplyRepeat.WEEKLY -> {
                val a = requireNotNull(o.optJSONArray("d"))
                (0 until a.length()).map { exactInt(a.opt(it)) ?: error("Invalid day") }.toSet()
            }
            AutoReplyRepeat.DAILY -> {
                require(!o.has("d"))
                emptySet()
            }
            else -> {
                // A legacy reader must not interpret these new rules as daily.
                require(o.optJSONArray("d")?.length() == 0)
                emptySet()
            }
        }
        val date = if (repeat == AutoReplyRepeat.ONCE)
            requireNotNull(AutoReplyDate.parse(o.opt("date") as? String ?: error("Invalid date"))) else null
        val monthDay = if (repeat == AutoReplyRepeat.MONTHLY)
            exactInt(o.opt("monthDay")) ?: error("Invalid monthly day") else null
        AutoReplySchedule(start, end, repeat, message, days, date, monthDay)
    }.getOrNull()

    private fun exactInt(value: Any?): Int? =
        if (value is Number || value is String) value.toString().toIntOrNull() else null

    private fun encode(schedule: AutoReplySchedule): JSONObject = JSONObject().apply {
        put("s", formatTime(schedule.startMin))
        put("e", formatTime(schedule.endMin))
        put("m", schedule.message)
        when (schedule.repeat) {
            AutoReplyRepeat.DAILY -> Unit
            AutoReplyRepeat.WEEKLY -> put("d", JSONArray().apply {
                schedule.days.sorted().forEach { put(it) }
            })
            AutoReplyRepeat.ONCE -> {
                put("r", "once")
                put("d", JSONArray())
                put("date", AutoReplyDate.encode(requireNotNull(schedule.date)))
            }
            AutoReplyRepeat.MONTHLY -> {
                put("r", "monthly")
                put("d", JSONArray())
                put("monthDay", requireNotNull(schedule.monthlyDay))
            }
        }
    }

    /** Persist ASCII independently of display locale. Also read localized
     * decimal digits that older formatters may already have stored. */
    internal fun formatTime(minute: Int): String =
        String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60)

    internal fun parseTime(value: String): Int? {
        val fields = value.trim().split(':')
        if (fields.size != 2 || fields[0].length !in 1..2 || fields[1].length != 2) return null
        fun number(s: String): Int? {
            var n = 0
            for (ch in s) {
                val digit = Character.digit(ch, 10)
                if (digit < 0) return null
                n = n * 10 + digit
            }
            return n
        }
        val h = number(fields[0]) ?: return null
        val m = number(fields[1]) ?: return null
        return (h * 60 + m).takeIf { h in 0..23 && m in 0..59 }
    }
}
