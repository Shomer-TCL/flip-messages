package com.shomer.messages.util

import android.app.AlarmManager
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
import com.shomer.messages.data.MmsStub
import com.shomer.messages.data.Repo
import com.shomer.messages.notify.NotificationHelper
import com.shomer.messages.notify.MessageNotificationKeys
import com.shomer.messages.ui.ThreadActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * "Remind me": a text (or a whole chat) pops back up as a notification at a
 * set time. Pressing the notification opens the chat at that message.
 *
 * Kept in its own SharedPreferences file, not the Room database, so adding
 * it needed no schema change (a schema bump would wipe the app's database).
 * Alarms are exact where the phone allows it (same rules as scheduled send)
 * and are set again after a reboot or an app update; a reminder whose time
 * passed while the phone was off fires as soon as the phone is back.
 */
object Reminders {

    data class Reminder(
        val id: Long,
        val convoId: Long,
        /** -1 = the chat as a whole */
        val messageId: Long,
        val at: Long
    )

    private const val FILE = "reminders"
    private const val KEY = "list"
    private const val CHANNEL = "reminders"

    private fun sp(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    @Synchronized
    fun all(context: Context): List<Reminder> {
        val raw = sp(context).getString(KEY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Reminder(
                    o.getLong("id"), o.getLong("convo"), o.optLong("msg", -1L),
                    o.getLong("at")
                )
            }.sortedBy { it.at }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    private fun save(context: Context, list: List<Reminder>) {
        val arr = JSONArray()
        list.forEach { r ->
            arr.put(JSONObject()
                .put("id", r.id).put("convo", r.convoId).put("msg", r.messageId)
                .put("at", r.at))
        }
        sp(context).edit().putString(KEY, arr.toString()).apply()
    }

    @Synchronized
    fun add(context: Context, convoId: Long, messageId: Long, at: Long): Reminder {
        val list = all(context)
        var id = System.currentTimeMillis()
        while (list.any { it.id == id }) id++
        val r = Reminder(id, convoId, messageId, at)
        save(context, list + r)
        setAlarm(context, r)
        DiagLog.log(context, "remind", "set id=$id convo=$convoId msg=$messageId at=$at")
        return r
    }

    @Synchronized
    fun cancel(context: Context, id: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(alarmPi(context, id))
        val key = MessageNotificationKeys.reminder(id)
        NotificationManagerCompat.from(context).cancel(key.tag, key.id)
        save(context, all(context).filterNot { it.id == id })
    }

    /** Boot, app update and app start: reschedule future alarms and try overdue ones. */
    fun rescheduleAll(context: Context) {
        val now = System.currentTimeMillis()
        // Give overdue reminders a fresh AlarmManager delivery after boot/update,
        // so the receiver's goAsync lease keeps the process alive for the lookup.
        all(context).forEach { setAlarm(context, it, maxOf(it.at, now + 1_000L)) }
    }

    internal fun rescheduleFuture(context: Context) {
        val now = System.currentTimeMillis()
        all(context).filter { it.at > now }.forEach { setAlarm(context, it) }
    }

    /** Called on foreground resume too, e.g. after the user changes notification permissions. */
    fun retryOverdue(context: Context) {
        val app = context.applicationContext
        val ids = all(app).filter { it.at <= System.currentTimeMillis() }.map { it.id }
        if (ids.isNotEmpty()) Repo.get(app).scope.launch { ids.forEach { fire(app, it) } }
    }

    /**
     * Do not consume an alarm merely because it fired. Android can reject/suppress the
     * notification without an exception. Keep the original due time for manual recovery.
     */
    suspend fun fire(context: Context, id: Long): Boolean {
        val r = all(context).firstOrNull { it.id == id } ?: return false
        if (r.at > System.currentTimeMillis()) return false
        return try {
            NotificationHelper.shadeAction(context, r.convoId) {
                if (visiblePreview(context, r) == null) false else postAndConsume(context, r)
            } ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // DB unavailable, channel disabled, or platform error: leave it recoverable.
            false
        }
    }

    @Synchronized
    private fun postAndConsume(context: Context, r: Reminder): Boolean {
        val list = all(context)
        // A concurrent cancel or another delivery already consumed this reminder.
        if (r !in list) return false
        if (!notify(context, r)) return false
        save(context, list.filterNot { it.id == r.id })
        return true
    }

    data class Preview(val title: String, val text: String)

    /** Never use the snapshot stored by older builds: the message may now be private/deleted. */
    suspend fun visiblePreview(context: Context, r: Reminder): Preview? {
        val repo = Repo.get(context)
        val convo = repo.db.conversations().byId(r.convoId) ?: return null
        if (convo.hidden || convo.notifBlocked) return null
        val text = if (r.messageId > 0) {
            val msg = repo.db.messages().byId(r.messageId) ?: return null
            if (msg.convoId != r.convoId || msg.deletedAt != null || msg.blockedByKeyword) return null
            when {
                MmsStub.isStub(msg.body) -> context.getString(R.string.snippet_mms_pending)
                msg.body.isNotBlank() -> msg.body.take(500)
                msg.isMms -> context.getString(R.string.snippet_attachment)
                else -> context.getString(R.string.remind_notif_chat)
            }
        } else context.getString(R.string.remind_notif_chat)
        return Preview(convo.displayTitle(), text)
    }

    suspend fun withVisibleTarget(context: Context, r: Reminder, open: (Intent) -> Unit): Boolean =
        NotificationHelper.shadeAction(context, r.convoId) {
            if (visiblePreview(context, r) == null) false
            else { open(openIntent(context, r)); true }
        } ?: false

    private fun setAlarm(context: Context, r: Reminder, at: Long = r.at) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = alarmPi(context, r.id)
        try {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                am.setWindow(AlarmManager.RTC_WAKEUP, at, 60_000L, pi)
            } else if (Build.VERSION.SDK_INT >= 23) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, at, pi)
            }
        } catch (_: SecurityException) {
            am.set(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    private fun piFlags(): Int {
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 23) flags = flags or PendingIntent.FLAG_IMMUTABLE
        return flags
    }

    private fun alarmPi(context: Context, id: Long): PendingIntent {
        val i = Intent(context, ReminderReceiver::class.java)
            .setAction("com.shomer.messages.REMIND.$id")
            .putExtra("reminder_id", id)
        return PendingIntent.getBroadcast(context, (id % Int.MAX_VALUE).toInt(), i, piFlags())
    }

    /** The intent that opens the chat (at the message, when there is one). */
    private fun openIntent(context: Context, r: Reminder): Intent =
        Intent(context, ThreadActivity::class.java).apply {
            putExtra(ThreadActivity.EXTRA_CONVO_ID, r.convoId)
            if (r.messageId > 0) putExtra(ThreadActivity.EXTRA_TARGET_MESSAGE_ID, r.messageId)
        }

    private fun notify(context: Context, r: Reminder): Boolean {
        val compat = NotificationManagerCompat.from(context)
        if (!compat.areNotificationsEnabled()) return false
        fun channelAllowsPosting(): Boolean {
            if (Build.VERSION.SDK_INT < 26) return true
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = nm.getNotificationChannel(CHANNEL) ?: return false
            if (channel.importance == NotificationManager.IMPORTANCE_NONE) return false
            if (Build.VERSION.SDK_INT >= 28) {
                val group = channel.group?.let(nm::getNotificationChannelGroup)
                if (group?.isBlocked == true) return false
            }
            return true
        }
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL) == null) {
                val ch = NotificationChannel(
                    CHANNEL, context.getString(R.string.channel_reminders),
                    NotificationManager.IMPORTANCE_HIGH)
                ch.enableVibration(true)
                ch.enableLights(true)
                ch.lightColor = android.graphics.Color.WHITE
                nm.createNotificationChannel(ch)
            }
        }
        if (!channelAllowsPosting()) return false
        val open = Intent(context, ReminderOpenActivity::class.java).apply {
            action = "${context.packageName}.REMIND_OPEN.${r.id}"
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("reminder_convo", r.convoId)
            putExtra("reminder_message", r.messageId)
        }
        val pi = PendingIntent.getActivity(context, (r.id % Int.MAX_VALUE).toInt(), open, piFlags())
        // Deliberately generic even in the unlocked shade: a posted notification can
        // outlive a subsequent delete/hide/block, and should never retain a sensitive preview.
        val title = context.getString(R.string.remind_notification_generic_title)
        val text = context.getString(R.string.remind_notification_generic_body)
        val b = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
        return try {
            val key = MessageNotificationKeys.reminder(r.id)
            compat.notify(key.tag, key.id, b.build())
            val enabled = compat.areNotificationsEnabled() && channelAllowsPosting()
            if (enabled) DiagLog.log(context, "remind", "fired id=${r.id}")
            enabled
        } catch (_: SecurityException) {
            false
        }
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra("reminder_id", -1L)
        if (id <= 0) return
        val pending = goAsync()
        val app = context.applicationContext
        Repo.get(app).scope.launch {
            try { Reminders.fire(app, id) } finally { pending.finish() }
        }
    }
}

/** Notification taps must reauthorize the same message/chat, not fall back to another row. */
class ReminderOpenActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val convo = intent.getLongExtra("reminder_convo", -1L)
        val msg = intent.getLongExtra("reminder_message", -1L)
        if (convo <= 0) { finish(); return }
        lifecycleScope.launch {
            try {
                if (!Reminders.withVisibleTarget(this@ReminderOpenActivity,
                        Reminders.Reminder(0, convo, msg, 0)) { startActivity(it) }) {
                    android.widget.Toast.makeText(this@ReminderOpenActivity,
                        R.string.remind_target_unavailable, android.widget.Toast.LENGTH_SHORT).show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                android.widget.Toast.makeText(this@ReminderOpenActivity,
                    R.string.remind_target_unavailable, android.widget.Toast.LENGTH_SHORT).show()
            } finally {
                finish()
            }
        }
    }
}
