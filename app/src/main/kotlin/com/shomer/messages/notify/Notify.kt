package com.shomer.messages.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.shomer.messages.R
import com.shomer.messages.data.ConversationEntity
import com.shomer.messages.data.MessageEntity
import com.shomer.messages.data.Repo
import com.shomer.messages.ui.ThreadActivity
import com.shomer.messages.util.Prefs
import com.shomer.messages.util.VibrationPattern
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object NotificationHelper {

    private val visibilityLock = Mutex()
    private const val OPEN = "open"
    private const val READ = "read"
    private const val REPLY = "reply"
    private const val CAR_REPLY = "car_reply"

    private const val DEFAULT_PREFIX = "messages_"
    private const val CONVO_PREFIX = "msg_"
    /** One shared quiet channel for muted conversations. Starts with
     *  DEFAULT_PREFIX so refreshAllChannels also clears it. */
    private const val MUTED_CHANNEL = "${DEFAULT_PREFIX}muted_v1"

    /** Effective settings after applying the per-conversation override, if any.
     *  tone: "" = system default sound, "silent" = none, else a sound URI. */
    private fun effectiveTone(context: Context, convo: ConversationEntity?): String {
        val perConvo = convo?.customTone.orEmpty()
        return if (perConvo.isNotBlank()) perConvo
        else Prefs.get(context).defaultTone
    }

    private fun effectiveVibrate(context: Context, convo: ConversationEntity?): Boolean =
        when (convo?.vibrateMode ?: 0) {
            1 -> true
            2 -> false
            else -> Prefs.get(context).shouldVibrate(context)
        }

    private fun soundUri(tone: String): android.net.Uri? = when (tone) {
        "silent" -> null
        "" -> android.media.RingtoneManager.getDefaultUri(
            android.media.RingtoneManager.TYPE_NOTIFICATION)
        else -> android.net.Uri.parse(tone)
    }

    /** Channels are immutable once created, so the id embeds the settings —
     *  changing tone or vibration simply produces a fresh channel. */
    private fun ensureChannel(context: Context, convo: ConversationEntity?): String {
        // muted: on Android 8+ the CHANNEL decides sound / vibration / light,
        // and builder.setSilent() alone does not stop a loud channel. So a
        // muted conversation always posts to its own quiet channel.
        if (convo != null && convo.muted) return ensureMutedChannel(context)
        val tone = effectiveTone(context, convo)
        val vibrate = effectiveVibrate(context, convo)
        val pattern = Prefs.get(context).vibratePattern
        val buzz = VibrationPattern.shouldBuzz(vibrate, pattern)
        val overridden = convo != null &&
            (convo.customTone.isNotBlank() || convo.vibrateMode != 0)
        // Per-pattern channels: Android 8+ locks a channel's vibration once
        // created. Default (and no-buzz) keep the old id so existing users
        // keep their current channel; any other pattern gets its own id and
        // waveform. Sound, per-chat tone/vibrate, mute and lights are unchanged.
        val key = VibrationPattern.channelKeyHash(tone, vibrate, pattern)
        val id = if (overridden) "$CONVO_PREFIX${convo!!.id}_$key" else "$DEFAULT_PREFIX$key"
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(id) == null) {
                val name = if (overridden) convo!!.displayTitle()
                else context.getString(R.string.channel_messages)
                val ch = NotificationChannel(id, name, NotificationManager.IMPORTANCE_HIGH)
                ch.enableVibration(buzz)
                // flip phones with a notification LED: blink for new messages
                ch.enableLights(true)
                ch.lightColor = android.graphics.Color.WHITE
                if (!buzz) ch.vibrationPattern = null
                else VibrationPattern.waveform(pattern)?.let { ch.vibrationPattern = it }
                val attrs = android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                ch.setSound(soundUri(tone), attrs)
                nm.createNotificationChannel(ch)
            }
        }
        return id
    }

    private fun ensureMutedChannel(context: Context): String {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(MUTED_CHANNEL) == null) {
                val ch = NotificationChannel(MUTED_CHANNEL,
                    context.getString(R.string.channel_muted), NotificationManager.IMPORTANCE_LOW)
                ch.setSound(null, null)
                ch.enableVibration(false)
                ch.vibrationPattern = null
                ch.enableLights(false)
                nm.createNotificationChannel(ch)
            }
        }
        return MUTED_CHANNEL
    }

    /** Shown from boot when the default-SMS role was lost across a reboot. */
    fun notifyDefaultLost(context: Context) {
        val open = NotificationOpenActivity.homeIntent(context)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 23) flags = flags or PendingIntent.FLAG_IMMUTABLE
        val pi = PendingIntent.getActivity(context, 997, open, flags)
        val builder = NotificationCompat.Builder(context, ensureChannel(context, null))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.default_lost_title))
            .setContentText(context.getString(R.string.default_lost_text))
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                context.getString(R.string.default_lost_text)))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        try {
            post(context, MessageNotificationKeys.role, builder.build())
        } catch (_: SecurityException) {}
    }

    fun createChannels(context: Context) {
        clearLegacyMessageAlerts(context)
        if (Build.VERSION.SDK_INT >= 26) ensureChannel(context, null)
    }

    /** Drop a conversation's channels when its sound settings change. */
    fun refreshConvoChannels(context: Context, convoId: Long) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notificationChannels
            .filter { it.id.startsWith("$CONVO_PREFIX${convoId}_") }
            .forEach { nm.deleteNotificationChannel(it.id) }
    }

    /** Drop everything when the APP-LEVEL defaults change (per-conversation channels
     *  can embed the app default vibrate/tone, so they're stale too). */
    fun refreshAllChannels(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notificationChannels
            .filter { it.id.startsWith(DEFAULT_PREFIX) || it.id.startsWith(CONVO_PREFIX) ||
                it.id == "messages" }
            .forEach { nm.deleteNotificationChannel(it.id) }
        ensureChannel(context, null)
    }

    // Serialize publishing and shade actions with hiding/blocking, not just their snapshots.
    suspend fun changeVisibility(context: Context, convoId: Long, change: suspend () -> Unit) {
        visibilityLock.withLock {
            withContext(NonCancellable) {
                change()
                if (!isEligible(context, convoId)) {
                    withdrawThread(context, convoId)
                    refreshSingleLocked(context)
                }
            }
        }
    }

    /** The whitelist / blacklist moved many chats at once: [change] returns the ones to look at again. */
    suspend fun changeFiltered(context: Context, change: suspend () -> Collection<Long>) {
        visibilityLock.withLock {
            withContext(NonCancellable) {
                val touched = change()
                // Even a still-eligible OTP-only chat may have had a full-text
                // notification before this filter change. Never leave it posted.
                for (id in touched) withdrawThread(context, id)
                if (touched.isNotEmpty()) refreshSingleLocked(context)
            }
        }
    }

    // A committed deletion and its shade withdrawal must run before another
    // incoming alert can re-read or publish that preview. Do not repost here:
    // Android can dismiss a card independently of this process and lock.
    internal suspend fun <T> deleteMessageContent(
        context: Context, change: suspend (withdraw: suspend (MessageEntity) -> Unit) -> T
    ): T = visibilityLock.withLock {
        withContext(NonCancellable) {
            change { removed -> withdrawDeletedPreviewsLocked(context, removed) }
        }
    }

    private fun previewExtras(convoId: Long, messageId: Long, related: Boolean) = Bundle().apply {
        putLong("dsms.preview.conversation", convoId)
        putLong("dsms.preview.message", messageId)
        putBoolean("dsms.preview.related", related)
    }

    private fun content(notification: android.app.Notification): IncomingAlertContent {
        val extras = notification.extras
        if (extras?.getBoolean("dsms.preview.count", false) == true) return IncomingAlertContent.Count
        val convoId = extras?.getLong("dsms.preview.conversation", -1L) ?: -1L
        val messageId = extras?.getLong("dsms.preview.message", -1L) ?: -1L
        return if (convoId > 0 && messageId > 0) IncomingAlertContent.Preview(convoId, messageId,
            extras?.getBoolean("dsms.preview.related", false) == true)
        else IncomingAlertContent.Legacy
    }

    private suspend fun withdrawDeletedPreviewsLocked(context: Context, m: MessageEntity) {
        val thread = MessageNotificationKeys.thread(m.convoId)
        val summary = MessageNotificationKeys.summary
        val shown = runCatching { active(context) }.getOrNull()
        if (shown == null) {
            // A manager read failure cannot be treated as proof that there
            // is no private preview. Limit fallback to the two possible keys.
            runCatching { remove(context, thread) }
            runCatching { remove(context, summary) }
            return
        }
        val visible = m.deletedAt == null && !m.blockedByKeyword
        val reducedCount = visible && !m.read && try {
            isEligible(context, m.convoId) || m.filterPass
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
          catch (_: Exception) { true }
        val removed = DeletedAlertContent(m.convoId, m.id, visible, reducedCount)
        for (entry in shown) {
            if (entry.tag == null && entry.notification.category == NotificationCompat.CATEGORY_MESSAGE &&
                visible && (entry.id == thread.id || entry.id == summary.id)) {
                runCatching { NotificationManagerCompat.from(context).cancel(entry.id) }
                continue
            }
            val key = when (entry.tag to entry.id) {
                thread.tag to thread.id -> thread
                summary.tag to summary.id -> summary
                else -> continue
            }
            val affected = runCatching { content(entry.notification).affectedByDeletion(removed) }
                .getOrDefault(true)
            if (affected) runCatching { remove(context, key) }
        }
    }

    internal suspend fun <T> shadeAction(context: Context, convoId: Long, action: suspend () -> T): T? =
        visibilityLock.withLock {
            if (!isEligible(context, convoId)) return@withLock null
            action()
        }

    internal suspend fun markAllFromShade(context: Context) {
        val repo = Repo.get(context)
        val marked = visibilityLock.withLock {
            if (Prefs.get(context).notifMode == "per_convo") return@withLock false
            repo.markIncomingShadeSummaryRead()
            refreshSingleLocked(context)
            true
        }
        // Summary refresh may run retention, which also takes visibilityLock.
        if (marked) repo.refreshAllConversationSummaries()
    }

    private suspend fun isEligible(context: Context, convoId: Long): Boolean =
        Repo.get(context).db.conversations().byId(convoId)?.let {
            NotificationPrivacy.eligible(it.hidden, it.notifBlocked,
                it.filtered && Repo.get(context).db.messages().unreadPassCount(it.id) == 0)
        } ?: false

    /** Mute ladder: hidden / notifBlocked -> nothing; muted -> silent; else full alert. */
    suspend fun notifyMessage(context: Context, snapshot: ConversationEntity, msg: MessageEntity, quiet: Boolean = false) {
        visibilityLock.withLock {
            val repo = Repo.get(context)
            val convo = repo.db.conversations().byId(snapshot.id) ?: return@withLock
            val current = repo.db.messages().visibleById(convo.id, msg.id) ?: return@withLock
            if (!NotificationPrivacy.eligible(convo.hidden, convo.notifBlocked, convo.filtered && !(convo.walled && current.filterCode.isNotEmpty()))) return@withLock
            if (current.read || current.deletedAt != null || current.blockedByKeyword || current.convoId != convo.id) return@withLock
            val single = Prefs.get(context).notifMode != "per_convo"
            val total = if (single) repo.db.messages().notificationUnread() else null
            if (total != null && total.total == 0) return@withLock
            if (total != null && total.conversations > 1) {
                postSummary(context, total.total, convo, quiet = quiet)
            } else {
                // Related message text must be read under the same lock as deletion.
                val text = try {
                    if (current.filterCode.isNotEmpty()) null else repo.reactionPreviewText(current)
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                  catch (_: Exception) { null }
                postThread(context, convo, current, text,
                    if (single) MessageNotificationKeys.summary else MessageNotificationKeys.thread(convo.id), total?.total ?: 0, quiet)
            }
        }
    }

    private fun postThread(context: Context, convo: ConversationEntity, msg: MessageEntity, preview: String?, key: MessageNotificationKey, unreadCount: Int, quiet: Boolean = false) {
        val title = convo.displayTitle()
        val text = when {
            com.shomer.messages.data.MmsStub.isStub(msg.body) ->
                context.getString(R.string.snippet_mms_pending)
            msg.body.isNotBlank() -> preview ?: msg.body
            else -> context.getString(if (msg.isMms) R.string.snippet_attachment else R.string.app_name)
        }

        val contentPi = requireNotNull(threadIntent(context, convo.id, OPEN))
        val markReadPi = requireNotNull(threadIntent(context, convo.id, READ))

        // MessagingStyle is required for Android Auto to read messages
        // aloud; phones render it like the old BigText, so nothing is lost
        val sender = androidx.core.app.Person.Builder().setName(title).build()
        val style = NotificationCompat.MessagingStyle(
            androidx.core.app.Person.Builder()
                .setName(context.getString(R.string.app_name)).build()
        )
            .setConversationTitle(if (convo.isGroup) title else null)
            .addMessage(text, msg.date, sender)
        val builder = NotificationCompat.Builder(context, ensureChannel(context, convo))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .addExtras(previewExtras(convo.id, msg.id, preview != null))
            .setStyle(style)
            .setContentIntent(contentPi)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, context.getString(R.string.action_mark_read), markReadPi)
            .apply { if (!convo.filtered) {
            addAction(run {
                // inline reply: RemoteInput text box in the notification shade
                // on phones that support it; unsupported shades just show the
                // action, which opens nothing worse than a no-op
                val remote = androidx.core.app.RemoteInput.Builder(ReplyReceiver.KEY_TEXT)
                    .setLabel(context.getString(R.string.action_reply)).build()
                val riPi = requireNotNull(threadIntent(context, convo.id, REPLY))
                NotificationCompat.Action.Builder(
                    0, context.getString(R.string.action_reply), riPi
                ).addRemoteInput(remote).build()
            })
            addInvisibleAction(run {
                // Android Auto: semantic reply, no UI on the phone
                val remote = androidx.core.app.RemoteInput.Builder(ReplyReceiver.KEY_TEXT)
                    .setLabel(context.getString(R.string.action_reply)).build()
                NotificationCompat.Action.Builder(
                    0, context.getString(R.string.action_reply),
                    requireNotNull(threadIntent(context, convo.id, CAR_REPLY))
                ).addRemoteInput(remote)
                    .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
                    .setShowsUserInterface(false)
                    .build()
            })
            } }
            .addInvisibleAction(
                NotificationCompat.Action.Builder(
                    0, context.getString(R.string.action_mark_read), markReadPi
                ).setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
                    .setShowsUserInterface(false)
                    .build()
            )
        if (convo.muted || quiet) {
            // muted or recovered uncertain delivery:  still shown, but no sound, no buzz, no light, no pop-up.
            // The quiet channel (8+) does the real work; these cover < 8 and
            // make an update of an existing notification (single mode id
            // 1000) not alert again.
            builder.setSilent(true)
            builder.setOnlyAlertOnce(true)
            builder.setPriority(NotificationCompat.PRIORITY_LOW)
            builder.setLights(0, 0, 0)
        } else {
            builder.setLights(android.graphics.Color.WHITE, 500, 500)
            if (Build.VERSION.SDK_INT < 26) {
                builder.setSound(soundUri(effectiveTone(context, convo)))
                builder.setVibrate(
                    VibrationPattern.preOVibrate(
                        effectiveVibrate(context, convo),
                        Prefs.get(context).vibratePattern
                    )
                )
            }
        }

        if (unreadCount > 1) {
            val count = context.getString(R.string.new_messages_count, unreadCount)
            builder.setContentTitle(context.getString(R.string.app_name))
                .setContentText(count)
                .setStyle(NotificationCompat.BigTextStyle().bigText(count))
                .addExtras(Bundle().apply { putBoolean("dsms.preview.count", true) })
                .setNumber(unreadCount)
        }
        try {
            post(context, key, builder.build())
        } catch (_: SecurityException) {}
    }

    private fun immutable(): Int = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0

    private fun threadIntent(
        context: Context, convoId: Long, kind: String, findOnly: Boolean = false, legacy: Boolean = false
    ): PendingIntent? {
        val target = when (kind) {
            OPEN -> if (legacy) ThreadActivity::class.java else NotificationOpenActivity::class.java
            READ -> MarkReadReceiver::class.java
            else -> ReplyReceiver::class.java
        }
        val intent = Intent(context, target).putExtra("convo_id", convoId)
        if (!legacy) intent.action = "${context.packageName}.notification.$kind.$convoId"
        if (kind == OPEN) {
            intent.putExtra(ThreadActivity.EXTRA_CONVO_ID, convoId)
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val requestCode = (convoId + when (kind) {
            READ -> 100_000
            REPLY -> 900_000
            CAR_REPLY -> 910_000
            else -> 0
        }).toInt()
        val mutability = when (kind) {
            REPLY, CAR_REPLY -> if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            else -> immutable()
        }
        val flags = mutability or (if (findOnly) PendingIntent.FLAG_NO_CREATE else PendingIntent.FLAG_UPDATE_CURRENT)
        return if (kind == OPEN) PendingIntent.getActivity(context, requestCode, intent, flags)
            else PendingIntent.getBroadcast(context, requestCode, intent, flags)
    }

    private fun withdrawThread(context: Context, convoId: Long) {
        cancel(context, convoId)
        for (kind in listOf(OPEN, READ, REPLY, CAR_REPLY)) {
            threadIntent(context, convoId, kind, findOnly = true)?.cancel()
            // Notifications posted by an earlier build used unsuffixed intent identities.
            threadIntent(context, convoId, kind, findOnly = true, legacy = true)?.cancel()
        }
    }

    fun cancel(context: Context, convoId: Long) {
        clearLegacyMessageAlerts(context)
        if (convoId > 0) remove(context, MessageNotificationKeys.thread(convoId))
    }

    /** Dismiss only Messages' incoming alerts; leave import progress, reminders, and role notices alone. */
    internal suspend fun clearMessageAlerts(context: Context) = visibilityLock.withLock {
        clearLegacyMessageAlerts(context)
        runCatching {
            active(context).filter { MessageNotificationKeys.isIncoming(it.tag) }
                .forEach { NotificationManagerCompat.from(context).cancel(it.tag, it.id) }
        }
        Unit
    }

    private fun active(context: Context) =
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).activeNotifications

    // Remove only untagged incoming alerts from earlier builds. Old role,
    // import and reminder posts are not CATEGORY_MESSAGE; leave them alone.
    private fun clearLegacyMessageAlerts(context: Context) {
        runCatching {
            val manager = NotificationManagerCompat.from(context)
            active(context).filter { it.tag == null &&
                it.notification.category == NotificationCompat.CATEGORY_MESSAGE
            }.forEach { manager.cancel(it.id) }
        }
    }

    private fun post(context: Context, key: MessageNotificationKey, notification: android.app.Notification) =
        NotificationManagerCompat.from(context).notify(key.tag, key.id, notification)

    private fun remove(context: Context, key: MessageNotificationKey) =
        NotificationManagerCompat.from(context).cancel(key.tag, key.id)

    internal suspend fun afterShadeRead(context: Context, convoId: Long) {
        visibilityLock.withLock {
            if (Repo.get(context).db.messages().unreadCount(convoId) == 0) cancel(context, convoId)
            refreshSingleLocked(context)
        }
    }

    private suspend fun refreshSingleLocked(context: Context) {
        val key = MessageNotificationKeys.summary
        if (Prefs.get(context).notifMode == "per_convo") { remove(context, key); return }
        // Updating a shade entry must not resurrect it after the user dismissed it.
        if (active(context).none { it.id == key.id && it.tag == key.tag }) return
        val total = Repo.get(context).db.messages().notificationUnread().total
        if (total <= 0) remove(context, key)
        else postSummary(context, total, null, quiet = true)
    }

    private fun postSummary(context: Context, total: Int, alertingConvo: ConversationEntity?, quiet: Boolean) {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or immutable()
        val home = NotificationOpenActivity.homeIntent(context)
        val markAll = Intent(context, MarkReadReceiver::class.java).putExtra("convo_id", -2L)
        val text = context.getString(R.string.new_messages_count, total)
        val builder = NotificationCompat.Builder(context, ensureChannel(context, alertingConvo))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setNumber(total)
            .addExtras(Bundle().apply { putBoolean("dsms.preview.count", true) })
            .setContentIntent(PendingIntent.getActivity(context, 999, home, flags))
            .addAction(0, context.getString(R.string.action_mark_all_read),
                PendingIntent.getBroadcast(context, 998, markAll, flags))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        if (quiet || alertingConvo?.muted == true) {
            builder.setSilent(true).setOnlyAlertOnce(true).setPriority(NotificationCompat.PRIORITY_LOW)
        } else {
            builder.setPriority(NotificationCompat.PRIORITY_HIGH).setLights(android.graphics.Color.WHITE, 500, 500)
            if (Build.VERSION.SDK_INT < 26) {
                builder.setSound(soundUri(effectiveTone(context, alertingConvo)))
                builder.setVibrate(VibrationPattern.preOVibrate(
                    effectiveVibrate(context, alertingConvo), Prefs.get(context).vibratePattern))
            }
        }
        try { post(context, MessageNotificationKeys.summary, builder.build()) } catch (_: SecurityException) {}
    }

}

class ReplyReceiver : BroadcastReceiver() {
    companion object { const val KEY_TEXT = "reply_text" }
    override fun onReceive(context: Context, intent: Intent) {
        val convoId = intent.getLongExtra("convo_id", -1L)
        if (convoId <= 0) return
        val text = androidx.core.app.RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(KEY_TEXT)?.toString()?.trim().orEmpty()
        if (text.isBlank()) return
        val pending = goAsync()
        val repo = Repo.get(context)
        repo.scope.launch {
            try {
                val sent = NotificationHelper.shadeAction(context, convoId) {
                    if (repo.sendText(convoId, text) == null) return@shadeAction false
                    repo.markIncomingThreadRead(convoId, fromShade = true)
                    true
                }
                if (sent == true) {
                    NotificationHelper.afterShadeRead(context, convoId)
                    repo.refreshConversation(convoId)
                }
            } catch (_: Exception) {} finally { pending.finish() }
        }
    }
}

class MarkReadReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val convoId = intent.getLongExtra("convo_id", -1L)
        if (convoId <= 0 && convoId != -2L) return
        val pending = goAsync()
        val repo = Repo.get(context)
        repo.scope.launch {
            try {
                if (convoId == -2L) {
                    NotificationHelper.markAllFromShade(context)
                } else {
                    val marked = NotificationHelper.shadeAction(context, convoId) {
                        repo.markIncomingThreadRead(convoId, fromShade = true)
                        true
                    }
                    if (marked != true) return@launch
                    NotificationHelper.afterShadeRead(context, convoId)
                    repo.refreshConversation(convoId)
                }
                com.shomer.messages.data.ChangeBus.ping()
            } finally {
                pending.finish()
            }
        }
    }
}


// The shade is an external UI; use fresh visibility rather than a previously built preview.
class NotificationOpenActivity : ComponentActivity() {
    companion object {
        private const val EXTRA_HOME = "message_notification_home"
        internal fun homeIntent(context: Context) = Intent(context, NotificationOpenActivity::class.java)
            .putExtra(EXTRA_HOME, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.getBooleanExtra(EXTRA_HOME, false)) {
            if (savedInstanceState == null) com.shomer.messages.ui.ChatNavigation.home(this)
            finish()
            return
        }
        val convoId = intent.getLongExtra("convo_id", -1L)
        if (convoId <= 0) { finish(); return }
        lifecycleScope.launch {
            try {
                NotificationHelper.shadeAction(this@NotificationOpenActivity, convoId) {
                    com.shomer.messages.ui.ChatFromAlert.open(this@NotificationOpenActivity,
                        Intent(this@NotificationOpenActivity, ThreadActivity::class.java)
                            .putExtra(ThreadActivity.EXTRA_CONVO_ID, convoId))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // Fail closed if conversation state is unavailable.
            } finally {
                finish()
            }
        }
    }
}
