package io.github.theonionsarewatching.nova.util

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.github.theonionsarewatching.nova.R
import io.github.theonionsarewatching.nova.ui.ThreadActivity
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
        val at: Long,
        val title: String,
        val text: String
    )

    private const val FILE = "reminders"
    private const val KEY = "list"
    private const val CHANNEL = "reminders"
    private const val NOTIF_BASE = 40_000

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
                    o.getLong("at"), o.optString("title"), o.optString("text")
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
                .put("at", r.at).put("title", r.title).put("text", r.text))
        }
        sp(context).edit().putString(KEY, arr.toString()).apply()
    }

    @Synchronized
    fun add(context: Context, convoId: Long, messageId: Long, at: Long, title: String, text: String): Reminder {
        val list = all(context)
        var id = System.currentTimeMillis()
        while (list.any { it.id == id }) id++
        val r = Reminder(id, convoId, messageId, at, title, text.take(500))
        save(context, list + r)
        setAlarm(context, r)
        DiagLog.log(context, "remind", "set id=$id convo=$convoId msg=$messageId at=$at")
        return r
    }

    @Synchronized
    fun cancel(context: Context, id: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(alarmPi(context, id))
        save(context, all(context).filterNot { it.id == id })
    }

    /** Boot, app update and app start: set every alarm again; fire overdue ones. */
    fun rescheduleAll(context: Context) {
        val now = System.currentTimeMillis()
        all(context).forEach { r ->
            if (r.at <= now) fire(context, r.id) else setAlarm(context, r)
        }
    }

    fun fire(context: Context, id: Long) {
        val r = synchronized(this) {
            val list = all(context)
            val found = list.firstOrNull { it.id == id } ?: return
            save(context, list.filterNot { it.id == id })
            found
        }
        notify(context, r)
    }

    private fun setAlarm(context: Context, r: Reminder) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = alarmPi(context, r.id)
        try {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                am.setWindow(AlarmManager.RTC_WAKEUP, r.at, 60_000L, pi)
            } else if (Build.VERSION.SDK_INT >= 23) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.at, pi)
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, r.at, pi)
            }
        } catch (_: SecurityException) {
            am.set(AlarmManager.RTC_WAKEUP, r.at, pi)
        }
    }

    private fun piFlags(): Int {
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 23) flags = flags or PendingIntent.FLAG_IMMUTABLE
        return flags
    }

    private fun alarmPi(context: Context, id: Long): PendingIntent {
        val i = Intent(context, ReminderReceiver::class.java)
            .setAction("io.github.fliptools.messages.REMIND.$id")
            .putExtra("reminder_id", id)
        return PendingIntent.getBroadcast(context, (id % Int.MAX_VALUE).toInt(), i, piFlags())
    }

    /** The intent that opens the chat (at the message, when there is one). */
    fun openIntent(context: Context, r: Reminder): Intent =
        Intent(context, ThreadActivity::class.java).apply {
            putExtra(ThreadActivity.EXTRA_CONVO_ID, r.convoId)
            if (r.messageId > 0) putExtra(ThreadActivity.EXTRA_TARGET_MESSAGE_ID, r.messageId)
        }

    private fun notify(context: Context, r: Reminder) {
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
        val open = openIntent(context, r).apply {
            action = "io.github.fliptools.messages.REMIND_OPEN.${r.id}"
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(context, (r.id % Int.MAX_VALUE).toInt(), open, piFlags())
        val title = context.getString(R.string.remind_notif_title, r.title)
        val text = r.text.ifBlank { context.getString(R.string.remind_notif_chat) }
        val b = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
        try {
            NotificationManagerCompat.from(context)
                .notify(NOTIF_BASE + (r.id % 10_000).toInt(), b.build())
            DiagLog.log(context, "remind", "fired id=${r.id}")
        } catch (_: SecurityException) {
            DiagLog.log(context, "remind", "fired id=${r.id} but notifications are not allowed")
        }
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra("reminder_id", -1L)
        if (id > 0) Reminders.fire(context, id)
    }
}
