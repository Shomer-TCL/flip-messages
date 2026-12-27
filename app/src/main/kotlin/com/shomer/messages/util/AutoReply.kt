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
                val parsed = (0 until d.length()).map { j -> d.optInt(j, -1) }
                if (parsed.isEmpty() || parsed.any { it !in 0..6 }) return@mapNotNull null
                parsed.toSet()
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

    /** Only exact bare ASCII digit senders can be opted into short-code replies. */
    fun isShortCode(address: String): Boolean = address.trim().matches(Regex("^[0-9]{3,7}$"))

    /** Caller supplies the current chat filter decision; a normal rule never becomes
     *  an authorization to reply to a blocked chat, or vice versa. */
    fun senderForReply(p: Prefs, convo: ConversationEntity, msg: MessageEntity,
                       blocked: Boolean = false): String? {
        if ((if (blocked) !p.arBlockedEnabled || p.chatFilterMode == ChatFilter.OFF else !p.arEnabled) ||
            msg.isMine || msg.deletedAt != null || msg.blockedByKeyword || convo.hidden ||
            (p.arSkipGroups && convo.isGroup) || msg.filterPass || VerificationCodes.shouldSuppressAutoReply(msg.body)
        ) return null
        val sender = msg.address.trim()
        if (!AutoReplyAddressPolicy.isOrdinaryPhone(sender) &&
            !(blocked && p.arBlockedShortCodes && AutoReplyAddressPolicy.isReplyableShortCode(sender))) return null
        val canonical = PhoneUtils.normalize(sender)
        val members = convo.addressList()
        if (canonical.isBlank() || (if (convo.isGroup) members.none { PhoneUtils.normalize(it) == canonical }
            else members.singleOrNull()?.let(PhoneUtils::normalize) != canonical)
        ) return null
        val aliases = setOf(key(sender), canonical) + members
            .filter { PhoneUtils.normalize(it) == canonical }.map(::key)
        // An explicit "never reply" override remains a safety veto in either channel.
        if (aliases.any(p::arOverrideOff)) return null
        if (!blocked) when (p.arMode) {
            "whitelist" -> if (p.arWhitelist.none { PhoneUtils.normalize(it) == canonical }) return null
            "blacklist" -> if (p.arBlacklist.any { PhoneUtils.normalize(it) == canonical }) return null
            "always" -> Unit
            else -> return null
        }
        return sender
    }

    internal data class Decision(val key: String, val text: String, val inputToken: String,
                                 val once: Boolean, val nextRotation: Int?,
                                 val blocked: Boolean = false, val sharedKey: String = key)

    // Existing normal ledger keys remain supported. The blocked ledger is
    // separate, and the shared fence/cooldown spans both channels.
    private fun channelKey(kind: String, key: String, blocked: Boolean): String =
        if (blocked) "ar_blocked_${kind}_$key" else "ar_${kind}_$key"

    private fun aliases(sender: String, convo: ConversationEntity): Set<String> {
        val canonical = PhoneUtils.normalize(sender)
        return setOf(key(sender), canonical) + convo.addressList()
            .filter { PhoneUtils.normalize(it) == canonical }.map(::key)
    }

    /** No preference mutation until the Repo proves an outbox insertion succeeded. */
    internal fun decide(p: Prefs, convo: ConversationEntity, msg: MessageEntity,
                        blocked: Boolean = false): Decision? {
        val sender = senderForReply(p, convo, msg, blocked) ?: return null
        val shared = PhoneUtils.normalize(sender)
        val k = shared
        val senderKeys = aliases(sender, convo)
        val token = AutoReplyDispatchGate.token(msg.id, msg.convoId, msg.date, msg.subId,
            msg.telephonyId, msg.providerFingerprint, msg.inboundPduDigest)
        val now = System.currentTimeMillis()
        val mode = if (blocked) p.arBlockedFrequency else p.arFrequency
        val interval = when (mode) {
            "every" -> LOOP_WINDOW_MS
            "interval" -> intervalMillis(p, blocked).coerceAtLeast(LOOP_WINDOW_MS)
            "once_conversation" -> LOOP_WINDOW_MS
            else -> return null
        }
        val once = mode == "once_conversation"
        fun ledger(alias: String, channel: Boolean) = AutoReplyLedger.Entry(
            p.sp.getBoolean(channelKey("conv", alias, channel), false),
            p.sp.getLong(channelKey("last", alias, channel), 0),
            AutoReplyDispatchGate.decode(p.sp.getString(channelKey("pending", alias, channel), null)),
            p.sp.getString(channelKey("last_source", alias, channel), null))
        val current = senderKeys.map { ledger(it, blocked) }
        val other = senderKeys.map { ledger(it, !blocked) }
        val sharedLedger = AutoReplyLedger.Entry(false, p.sp.getLong("ar_loop_last_$shared", 0),
            AutoReplyDispatchGate.decode(p.sp.getString("ar_loop_pending_$shared", null)),
            p.sp.getString("ar_loop_source_$shared", null))
        if (!AutoReplyLedger.permits(current, other + sharedLedger, token, now, once, interval)) return null

        var nextRotation: Int? = null
        val message = if (blocked) p.arBlockedMessage.trim() else {
            val override = senderKeys.firstNotNullOfOrNull { alias ->
                p.arOverrideMsg(alias).takeIf(String::isNotBlank)
            }.orEmpty()
            val active = schedulesActiveNow(p)
            when {
                override.isNotBlank() -> override
                active.isNotEmpty() -> active.first()
                else -> {
                    val pool = listOf(p.arMessage, p.arAlt1, p.arAlt2).filter { it.isNotBlank() }
                    if (pool.isEmpty()) return null
                    val idx = p.arRotateIdx.coerceAtLeast(0) % pool.size
                    nextRotation = (idx + 1) % pool.size
                    pool[idx]
                }
            }.trim()
        }
        return if (message.isEmpty()) null else Decision(k, message, token, once, nextRotation, blocked, shared)
    }

    /** Called after preflight and immediately before the outbox insert. */
    internal fun arm(p: Prefs, action: Decision): Boolean {
        val fence = AutoReplyDispatchGate.Fence(action.inputToken, System.currentTimeMillis()).encode()
        return p.sp.edit().putString(channelKey("pending", action.key, action.blocked), fence)
            .putString("ar_loop_pending_${action.sharedKey}", fence).commit()
    }

    /** Called only after the exact outbox write returned its durable ID. */
    internal fun recordAccepted(p: Prefs, action: Decision): Boolean {
        val now = System.currentTimeMillis()
        val e = p.sp.edit().remove(channelKey("pending", action.key, action.blocked))
            .remove("ar_loop_pending_${action.sharedKey}")
            .putString(channelKey("last_source", action.key, action.blocked), action.inputToken)
            .putString("ar_loop_source_${action.sharedKey}", action.inputToken)
            .putLong("ar_loop_last_${action.sharedKey}", now)
            .putLong(channelKey("last", action.key, action.blocked), now)
        if (action.once) e.putBoolean(channelKey("conv", action.key, action.blocked), true)
        if (!action.blocked) action.nextRotation?.let { e.putInt("ar_rotate_idx", it) }
        return e.commit()
    }

    /** Native scheduling enforces the same upper bound as AutoReplyFreshness. */
    fun delaySeconds(p: Prefs, blocked: Boolean = false): Int =
        (if (blocked) p.arBlockedDelaySeconds else p.arDelaySeconds).coerceIn(0, 120)

    /** Messages of every schedule window active right now (a window that
     *  crosses midnight counts when either side of it does). */
    fun schedulesActiveNow(p: Prefs): List<String> {
        val c = Calendar.getInstance()
        val nowMin = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
        val today = c.get(Calendar.DAY_OF_WEEK) - 1  // Calendar.SUNDAY == 1 -> 0
        return parseSchedules(p).filter { sch ->
            AutoReplyWindow.isActive(sch.startMin, sch.endMin, sch.days, today, nowMin)
        }.map { it.message }
    }

    fun intervalMillis(p: Prefs, blocked: Boolean = false): Long {
        val mult = when (if (blocked) p.arBlockedIntervalUnit else p.arIntervalUnit) {
            "minutes" -> 60_000L
            "hours" -> 3_600_000L
            "days" -> 86_400_000L
            "weeks" -> 604_800_000L
            "months" -> 30L * 86_400_000L
            else -> 3_600_000L
        }
        return (if (blocked) p.arBlockedIntervalValue else p.arIntervalValue).coerceIn(1, 10_000) * mult
    }
}
