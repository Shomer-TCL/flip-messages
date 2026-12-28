package com.shomer.messages.util

import android.telephony.PhoneNumberUtils
import com.shomer.messages.data.ConversationEntity
import com.shomer.messages.data.MessageEntity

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

    internal fun parseSchedules(p: Prefs): List<AutoReplySchedule> =
        AutoReplyScheduleStore.read(p.arSchedulesJson).entries.map { it.schedule }

    /** Historic raw preference alias (not an authorization/recipient identity). */
    fun key(address: String): String =
        PhoneNumberUtils.normalizeNumber(address) ?: address.trim()

    /** A bare shortcode remains a shortcode, even where Android would accept
     * seven digits as a national subscriber number. No suffix matching. */
    internal fun identity(address: String): String =
        if (isShortCode(address)) address.trim() else PhoneUtils.normalize(address)

    /** Resolve old raw-number keys as well as canonical ones. Prefer an exact
     * canonical custom message and make the remaining precedence stable. */
    internal fun overrideKeys(p: Prefs, address: String): Set<String> {
        val canonical = identity(address)
        return AutoReplyConfig.matchingAliases(listOf(canonical, key(address)), p.sp.all.keys,
            listOf("ar_off_", "ar_msg_"), canonical, ::identity)
    }

    /** Only exact bare ASCII digit senders can be opted into short-code replies. */
    fun isShortCode(address: String): Boolean = address.trim().matches(Regex("^[0-9]{3,7}$"))

    /** Caller supplies the current chat filter decision; a normal rule never becomes
     *  an authorization to reply to a blocked chat, or vice versa. */
    fun senderForReply(p: Prefs, convo: ConversationEntity, msg: MessageEntity,
                       blocked: Boolean = false): String? {
        if (!AutoReplyConfig.validTiming(p.sp.all, blocked) ||
            (if (blocked) !p.arBlockedEnabled || p.chatFilterMode !in setOf(ChatFilter.WHITELIST, ChatFilter.BLACKLIST) else !p.arEnabled) ||
            msg.convoId != convo.id || msg.isMine || msg.mmsIncomplete || msg.deletedAt != null || msg.blockedByKeyword || convo.hidden ||
            (p.arSkipGroups && convo.isGroup) || msg.filterPass || VerificationCodes.shouldSuppressAutoReply(msg.body)
        ) return null
        val sender = msg.address.trim()
        if (!AutoReplyAddressPolicy.isOrdinaryPhone(sender) &&
            !(blocked && p.arBlockedShortCodes && AutoReplyAddressPolicy.isReplyableShortCode(sender))) return null
        val canonical = identity(sender)
        val members = convo.addressList()
        if (canonical.isBlank() || (if (convo.isGroup) members.none { identity(it) == canonical }
            else members.singleOrNull()?.let(::identity) != canonical)
        ) return null
        val aliases = overrideKeys(p, sender) + members
            .filter { identity(it) == canonical }.flatMap { overrideKeys(p, it) }
        // An explicit "never reply" override remains a safety veto in either channel.
        if (aliases.any(p::arOverrideOff)) return null
        if (!blocked) when (p.arMode) {
            "whitelist" -> if (!AutoReplyConfig.validAudience(p.sp.getString("ar_whitelist", "").orEmpty()) ||
                p.arWhitelist.none { identity(it) == canonical }) return null
            "blacklist" -> if (!AutoReplyConfig.validAudience(p.sp.getString("ar_blacklist", "").orEmpty()) ||
                p.arBlacklist.any { identity(it) == canonical }) return null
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

    private fun aliases(p: Prefs, sender: String, convo: ConversationEntity): Set<String> {
        val canonical = identity(sender)
        // Include the old PhoneUtils short-code key solely as a conservative
        // receipt alias so a pre-upgrade attempt cannot escape cooldown. Also
        // find old raw ledger keys when a provider changes number formatting.
        val initial = linkedSetOf(canonical, key(sender), PhoneUtils.normalize(sender)) +
            convo.addressList().filter { identity(it) == canonical }.map(::key)
        val prefixes = listOf("ar_blocked_last_source_", "ar_blocked_pending_", "ar_blocked_last_",
            "ar_blocked_conv_", "ar_last_source_", "ar_loop_pending_", "ar_loop_source_",
            "ar_loop_last_", "ar_pending_", "ar_last_", "ar_conv_")
        return AutoReplyConfig.matchingAliases(initial, p.sp.all.keys, prefixes, canonical, ::identity)
    }

    /** No preference mutation until the Repo proves an outbox insertion succeeded. */
    internal fun decide(p: Prefs, convo: ConversationEntity, msg: MessageEntity,
                        blocked: Boolean = false): Decision? {
        val sender = senderForReply(p, convo, msg, blocked) ?: return null
        val shared = identity(sender)
        val k = shared
        val senderKeys = aliases(p, sender, convo)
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
        val sharedLedger = senderKeys.map { alias ->
            AutoReplyLedger.Entry(false, p.sp.getLong("ar_loop_last_$alias", 0),
                AutoReplyDispatchGate.decode(p.sp.getString("ar_loop_pending_$alias", null)),
                p.sp.getString("ar_loop_source_$alias", null))
        }
        if (!AutoReplyLedger.permits(current, other + sharedLedger, token, now, once, interval)) return null

        var nextRotation: Int? = null
        val message = if (blocked) p.arBlockedMessage.trim() else {
            val override = overrideKeys(p, sender).firstNotNullOfOrNull { alias ->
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
        val localNow = AutoReplyDate.localCalendar()
        return parseSchedules(p).filter { it.isActive(localNow) }.map { it.message }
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
