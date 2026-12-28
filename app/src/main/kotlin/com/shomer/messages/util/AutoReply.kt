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

    /** Structured diagnostic only: names contain no sender, body, recipient,
     * message text, or user settings value. Repo logs these only when enabled. */
    internal enum class EligibilityReason {
        ELIGIBLE, CHANNEL_DISABLED, FILTER_OFF, INVALID_CONFIG, INVALID_TIMING,
        WRONG_CONVERSATION, OUTGOING, INCOMPLETE, DELETED, KEYWORD, HIDDEN,
        GROUP_SKIPPED, FILTER_PASS, VERIFICATION, ADDRESS_NOT_REPLYABLE,
        SENDER_NOT_MEMBER, NEVER_OVERRIDE, AUDIENCE
    }

    /** Caller supplies the current chat filter decision; the normal and blocked
     * rules never authorize each other. A malformed preference cannot widen the
     * audience. No diagnostic result exposes the actual configured values. */
    internal fun eligibilityReason(p: Prefs, convo: ConversationEntity, msg: MessageEntity,
                                   blocked: Boolean = false): EligibilityReason = try {
        checkEligibility(p, convo, msg, blocked)
    } catch (_: Exception) { EligibilityReason.INVALID_CONFIG }

    private fun checkEligibility(p: Prefs, convo: ConversationEntity, msg: MessageEntity,
                                 blocked: Boolean): EligibilityReason {
        val values = p.sp.all
        val storedFilterMode = if (values.containsKey("chat_filter_mode")) values["chat_filter_mode"] as? String else ChatFilter.OFF
        if (storedFilterMode == null || storedFilterMode !in ChatFilter.MODES) return EligibilityReason.INVALID_CONFIG
        if (if (blocked) !p.arBlockedEnabled else !p.arEnabled) return EligibilityReason.CHANNEL_DISABLED
        if (blocked && storedFilterMode == ChatFilter.OFF) return EligibilityReason.FILTER_OFF
        if (!AutoReplyConfig.validTiming(values, blocked)) return EligibilityReason.INVALID_TIMING
        if (msg.convoId != convo.id) return EligibilityReason.WRONG_CONVERSATION
        if (msg.isMine) return EligibilityReason.OUTGOING
        if (msg.mmsIncomplete) return EligibilityReason.INCOMPLETE
        if (msg.deletedAt != null) return EligibilityReason.DELETED
        if (msg.blockedByKeyword) return EligibilityReason.KEYWORD
        if (convo.hidden) return EligibilityReason.HIDDEN
        if (p.arSkipGroups && convo.isGroup) return EligibilityReason.GROUP_SKIPPED
        if (msg.filterPass) return EligibilityReason.FILTER_PASS
        if (VerificationCodes.shouldSuppressAutoReply(msg.body)) return EligibilityReason.VERIFICATION
        val sender = msg.address.trim()
        if (!AutoReplyAddressPolicy.isOrdinaryPhone(sender) &&
            !(blocked && p.arBlockedShortCodes && AutoReplyAddressPolicy.isReplyableShortCode(sender)))
            return EligibilityReason.ADDRESS_NOT_REPLYABLE
        val canonical = identity(sender)
        val members = convo.addressList()
        if (canonical.isBlank() || (if (convo.isGroup) members.none { identity(it) == canonical }
            else members.singleOrNull()?.let(::identity) != canonical))
            return EligibilityReason.SENDER_NOT_MEMBER
        val aliases = overrideKeys(p, sender) + members
            .filter { identity(it) == canonical }.flatMap { overrideKeys(p, it) }
        // An explicit "never reply" override remains a safety veto in either channel.
        if (aliases.any(p::arOverrideOff)) return EligibilityReason.NEVER_OVERRIDE
        if (!blocked) when (p.arMode) {
            "whitelist" -> {
                if (!AutoReplyConfig.validAudience(p.sp.getString("ar_whitelist", "").orEmpty()))
                    return EligibilityReason.INVALID_CONFIG
                if (p.arWhitelist.none { identity(it) == canonical }) return EligibilityReason.AUDIENCE
            }
            "blacklist" -> {
                if (!AutoReplyConfig.validAudience(p.sp.getString("ar_blacklist", "").orEmpty()))
                    return EligibilityReason.INVALID_CONFIG
                if (p.arBlacklist.any { identity(it) == canonical }) return EligibilityReason.AUDIENCE
            }
            "always" -> Unit
            else -> return EligibilityReason.INVALID_CONFIG
        }
        return EligibilityReason.ELIGIBLE
    }

    fun senderForReply(p: Prefs, convo: ConversationEntity, msg: MessageEntity,
                       blocked: Boolean = false): String? =
        msg.address.trim().takeIf { eligibilityReason(p, convo, msg, blocked) == EligibilityReason.ELIGIBLE }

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
        val prefixes = listOf("ar_blocked_last_source_", "ar_blocked_last_clock_", "ar_blocked_pending_clock_",
            "ar_blocked_pending_", "ar_blocked_last_", "ar_blocked_conv_", "ar_last_source_",
            "ar_loop_pending_clock_", "ar_loop_last_clock_", "ar_loop_pending_", "ar_loop_source_",
            "ar_loop_last_", "ar_pending_clock_", "ar_last_clock_", "ar_pending_", "ar_last_", "ar_conv_")
        return AutoReplyConfig.matchingAliases(initial, p.sp.all.keys, prefixes, canonical, ::identity)
    }

    private fun resolveClock(p: Prefs, key: String, wall: Long, source: String?,
                             now: AutoReplyClock.Sample): AutoReplyClock.Stamp? {
        val result = AutoReplyClock.resolve(now, wall, source, p.sp.getString(key, null))
        // Repair timing metadata only. This consumes no quota, records no
        // sending consent or acceptance, and preserves the old input token.
        if (result.persist) result.stamp?.let {
            runCatching { p.sp.edit().putString(key, it.encode()).commit() }
        }
        return result.stamp
    }

    /** No quota mutation until Repo durably claims the authorized carrier handoff.
     * Merely repair a future legacy receipt's clock anchor when necessary. */
    internal fun decide(p: Prefs, convo: ConversationEntity, msg: MessageEntity,
                        blocked: Boolean = false): Decision? {
        val sender = senderForReply(p, convo, msg, blocked) ?: return null
        val shared = identity(sender)
        val k = shared
        val senderKeys = aliases(p, sender, convo)
        val token = AutoReplyDispatchGate.token(msg.id, msg.convoId, msg.date, msg.subId,
            msg.telephonyId, msg.providerFingerprint, msg.inboundPduDigest)
        val clock = p.autoReplyClock()
        val now = clock.wall
        if (now <= 0) return null
        val mode = if (blocked) p.arBlockedFrequency else p.arFrequency
        val interval = when (mode) {
            "every" -> LOOP_WINDOW_MS
            "interval" -> intervalMillis(p, blocked).coerceAtLeast(LOOP_WINDOW_MS)
            "once_conversation" -> LOOP_WINDOW_MS
            else -> return null
        }
        val once = mode == "once_conversation"
        fun ledger(alias: String, channel: Boolean): AutoReplyLedger.Entry {
            val onceUsed = p.sp.getBoolean(channelKey("conv", alias, channel), false)
            val last = p.sp.getLong(channelKey("last", alias, channel), 0)
            val source = p.sp.getString(channelKey("last_source", alias, channel), null)
            val pending = AutoReplyDispatchGate.decode(p.sp.getString(channelKey("pending", alias, channel), null))
            return AutoReplyLedger.Entry(onceUsed, last, pending, source,
                resolveClock(p, channelKey("last_clock", alias, channel), last, source, clock),
                resolveClock(p, channelKey("pending_clock", alias, channel), pending?.armedAt ?: 0, pending?.token, clock))
        }
        val current = senderKeys.map { ledger(it, blocked) }
        val other = senderKeys.map { ledger(it, !blocked) }
        val sharedLedger = senderKeys.map { alias ->
            val last = p.sp.getLong("ar_loop_last_$alias", 0)
            val source = p.sp.getString("ar_loop_source_$alias", null)
            val pending = AutoReplyDispatchGate.decode(p.sp.getString("ar_loop_pending_$alias", null))
            AutoReplyLedger.Entry(false, last, pending, source,
                resolveClock(p, "ar_loop_last_clock_$alias", last, source, clock),
                resolveClock(p, "ar_loop_pending_clock_$alias", pending?.armedAt ?: 0, pending?.token, clock))
        }
        if (!AutoReplyLedger.permits(current, other + sharedLedger, token, now, once, interval, clock)) return null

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
        val clock = p.autoReplyClock()
        if (clock.wall <= 0) return false
        val fence = AutoReplyDispatchGate.Fence(action.inputToken, clock.wall).encode()
        val stamp = AutoReplyClock.stamp(clock, source = action.inputToken).encode()
        return p.sp.edit().putString(channelKey("pending", action.key, action.blocked), fence)
            .putString(channelKey("pending_clock", action.key, action.blocked), stamp)
            .putString("ar_loop_pending_${action.sharedKey}", fence)
            .putString("ar_loop_pending_clock_${action.sharedKey}", stamp).commit()
    }

    /** Called only after the exact automatic provider-dispatch claim is durable,
     * before handing data to the carrier. A known pre-handoff failure consumes no quota. */
    internal fun recordAccepted(p: Prefs, action: Decision): Boolean {
        val sampled = p.autoReplyClock()
        // Carrier ownership is already durable. Even if the user moved the
        // wall clock before 1970 since arm, preserve the quota/source receipt.
        val clock = sampled.copy(wall = sampled.wall.coerceAtLeast(1L))
        val now = clock.wall
        val stamp = AutoReplyClock.stamp(clock, source = action.inputToken).encode()
        val e = p.sp.edit().remove(channelKey("pending", action.key, action.blocked))
            .remove(channelKey("pending_clock", action.key, action.blocked))
            .remove("ar_loop_pending_${action.sharedKey}")
            .remove("ar_loop_pending_clock_${action.sharedKey}")
            .putString(channelKey("last_source", action.key, action.blocked), action.inputToken)
            .putString("ar_loop_source_${action.sharedKey}", action.inputToken)
            .putLong("ar_loop_last_${action.sharedKey}", now)
            .putString("ar_loop_last_clock_${action.sharedKey}", stamp)
            .putLong(channelKey("last", action.key, action.blocked), now)
            .putString(channelKey("last_clock", action.key, action.blocked), stamp)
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
