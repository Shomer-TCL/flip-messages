package com.shomer.messages.util

import android.telephony.PhoneNumberUtils
import com.shomer.messages.data.ConversationEntity
import com.shomer.messages.data.MessageEntity
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * Auto-reply decision engine. Pure logic: given the app's settings and one
 * incoming message it either returns the message to send or null for
 * silence. The send orchestration (delay, cancel-if-user-replied-first) is
 * Repo.maybeAutoReply; the settings screens are ui.settings.AutoReplyUi and
 * res/xml/preferences_auto_reply.xml.
 */
object AutoReply {

    /** In "reply to every message" mode a sender stays silent for this long
     *  after an auto-reply, so two always-on devices can't loop forever. */
    const val LOOP_WINDOW_MS: Long = 5 * 60 * 1000L

    val DAY_NAMES = arrayOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")

    class Schedule(val startMin: Int, val endMin: Int, val days: Set<Int>?, val message: String) {
        fun label(): String {
            val day = when (days) {
                null -> "every day"
                else -> days.sorted().joinToString(",") { DAY_NAMES[it] }
            }
            return "$day ${fmt(startMin)}-${fmt(endMin)}: \"$message\""
        }
    }

    fun fmt(min: Int): String = String.format("%02d:%02d", min / 60, min % 60)

    /** "HH:MM" -> minutes from midnight, or null. */
    fun parseTime(s: String): Int? {
        val m = Regex("^(\\d{1,2}):(\\d{2})$").find(s.trim()) ?: return null
        val h = m.groupValues[1].toIntOrNull() ?: return null
        val mm = m.groupValues[2].toIntOrNull() ?: return null
        if (h !in 0..23 || mm !in 0..59) return null
        return h * 60 + mm
    }

    fun parseSchedules(p: Prefs): List<Schedule> = try {
        val arr = JSONArray(p.arSchedulesJson)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val s = parseTime(o.optString("s")) ?: return@mapNotNull null
            val e = parseTime(o.optString("e")) ?: return@mapNotNull null
            val msg = o.optString("m")
            if (msg.isBlank()) return@mapNotNull null
            val days = if (o.has("d")) {
                val d = o.optJSONArray("d") ?: return@mapNotNull null
                (0 until d.length()).mapNotNull { j ->
                    d.optInt(j, -1).takeIf { it in 0..6 }
                }.toSet()
            } else null
            Schedule(s, e, days, msg)
        }
    } catch (_: Exception) { emptyList() }

    fun writeSchedules(p: Prefs, list: List<Schedule>) {
        val arr = JSONArray()
        list.forEach { sch ->
            val o = JSONObject()
            o.put("s", fmt(sch.startMin))
            o.put("e", fmt(sch.endMin))
            o.put("m", sch.message)
            sch.days?.let { d ->
                val a = JSONArray()
                d.sorted().forEach { a.put(it) }
                o.put("d", a)
            }
            arr.put(o)
        }
        p.arSchedulesJson = arr.toString()
    }

    /** Digits and plus only, so 1 (555) 123-4567 and +15551234567 match. */
    fun key(address: String): String =
        PhoneNumberUtils.normalizeNumber(address) ?: address.trim()

    /** A short code is a bare 3-7 digit sender (banks, OTP senders, alert
     *  services); an email-to-SMS gateway is never answered either. */
    fun isShortCode(address: String): Boolean {
        val a = address.trim()
        if (a.isEmpty() || a.contains("@")) return true
        if (a.startsWith("+")) return false
        val digits = a.filter { it.isDigit() }
        return a.none { it.isLetter() } && digits.length in 3..7
    }

    /** One rotation cursor shared by all conversations: trivial storage, and
     *  repeated senders still don't get an identical reply every time. */
    private fun rotate(p: Prefs, pool: List<String>): String {
        val idx = p.arRotateIdx % pool.size
        p.arRotateIdx = idx + 1
        return pool[idx]
    }

    /** Validate the recorded sender and actual membership, not the first group participant. */
    fun senderForReply(p: Prefs, convo: ConversationEntity, msg: MessageEntity): String? {
        if (!p.arEnabled || msg.isMine || msg.deletedAt != null || msg.blockedByKeyword ||
            (p.arSkipGroups && convo.isGroup)
        ) return null
        val sender = msg.address.trim()
        if (!AutoReplyAddressPolicy.isOrdinaryPhone(sender) || isShortCode(sender)) return null
        val senderKey = key(sender)
        val members = convo.addressList()
        if (senderKey.isBlank() || (if (convo.isGroup) members.none { key(it) == senderKey }
            else members.singleOrNull()?.let(::key) != senderKey)
        ) return null
        if (p.arOverrideOff(senderKey)) return null
        when (p.arMode) {
            "whitelist" -> if (p.arWhitelist.none { key(it) == senderKey }) return null
            "blacklist" -> if (p.arBlacklist.any { key(it) == senderKey }) return null
        }
        return sender
    }

    /** The caller serializes decision + enqueue and re-evaluates after the delay. */
    fun decide(p: Prefs, convo: ConversationEntity, msg: MessageEntity): String? {
        val k = key(senderForReply(p, convo, msg) ?: return null)
        // what to send: an active scheduled window names the message; the
        // default message (with optional rotation) covers everything else
        val override = p.arOverrideMsg(k)
        val active = schedulesActiveNow(p)
        val message = when {
            override.isNotBlank() -> override
            active.isNotEmpty() -> active.first()
            else -> {
                val pool = listOf(p.arMessage, p.arAlt1, p.arAlt2).filter { it.isNotBlank() }
                if (pool.isEmpty()) return null else rotate(p, pool)
            }
        }.trim()
        if (message.isEmpty()) return null
        // how often
        val now = System.currentTimeMillis()
        return when (p.arFrequency) {
            "every" ->
                if (now - p.arLast(k) < LOOP_WINDOW_MS) null
                else { p.setArLast(k, now); message }
            "interval" ->
                if (now - p.arLast(k) < intervalMillis(p)) null
                else { p.setArLast(k, now); message }
            else -> // once per conversation
                if (p.arConvReplied(k)) null
                else { p.setArConvReplied(k); message }
        }
    }

    /** Messages of every schedule window active right now (a window that
     *  crosses midnight counts when either side of it does). */
    fun schedulesActiveNow(p: Prefs): List<String> {
        val c = Calendar.getInstance()
        val nowMin = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
        val today = c.get(Calendar.DAY_OF_WEEK) - 1  // Calendar.SUNDAY == 1 -> 0
        return parseSchedules(p).filter { sch ->
            val dayOk = sch.days == null || today in sch.days
            val inWindow = if (sch.startMin <= sch.endMin)
                nowMin in sch.startMin..sch.endMin
            else nowMin >= sch.startMin || nowMin <= sch.endMin
            dayOk && inWindow
        }.map { it.message }
    }

    fun intervalMillis(p: Prefs): Long {
        val mult = when (p.arIntervalUnit) {
            "minutes" -> 60_000L
            "hours" -> 3_600_000L
            "days" -> 86_400_000L
            "weeks" -> 604_800_000L
            "months" -> 30L * 86_400_000L
            else -> 3_600_000L
        }
        return p.arIntervalValue.coerceAtLeast(1) * mult
    }
}
