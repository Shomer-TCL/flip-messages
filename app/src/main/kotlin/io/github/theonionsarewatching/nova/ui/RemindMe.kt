package io.github.theonionsarewatching.nova.ui

import android.app.Activity
import android.app.AlertDialog
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.widget.Toast
import io.github.theonionsarewatching.nova.R
import io.github.theonionsarewatching.nova.util.Reminders
import java.util.Calendar

/**
 * Key-friendly "Remind me" chooser and the "Reminders" list (main menu).
 * One plain list each, so UP/DOWN + OK is all it takes on a flip phone.
 */
object RemindMe {

    /** Ask when, then save the reminder. messageId = -1 for the whole chat. */
    fun pick(activity: Activity, convoId: Long, messageId: Long, title: String, text: String) {
        val now = Calendar.getInstance()
        val choices = ArrayList<Pair<String, () -> Unit>>()
        val save = { at: Long ->
            Reminders.add(activity, convoId, messageId, at, title, text)
            Toast.makeText(activity, activity.getString(R.string.remind_set_fmt, whenText(activity, at)),
                Toast.LENGTH_LONG).show()
        }
        fun preset(label: Int, at: Long) {
            choices += activity.getString(label, timeText(activity, at)) to { save(at) }
        }
        val inHour = now.timeInMillis + 60 * 60_000L
        preset(R.string.remind_in_1h, inHour)
        preset(R.string.remind_in_3h, now.timeInMillis + 3 * 60 * 60_000L)
        // "This evening" (6 PM) only while there is still most of an hour to go
        val evening = atClock(0, 18)
        if (evening - now.timeInMillis > 60 * 60_000L) preset(R.string.remind_this_evening, evening)
        preset(R.string.remind_tomorrow_morning, atClock(1, 9))
        choices += activity.getString(R.string.remind_pick_time) to {
            ScheduleTimePicker.show(activity, R.string.remind_me, R.string.remind_confirm) { at -> save(at) }
        }
        AlertDialog.Builder(activity)
            .setCustomTitle(Dialogs.title(activity, activity.getString(R.string.remind_me)))
            .setItems(choices.map { it.first }.toTypedArray()) { _, w -> choices[w].second() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** "Reminders" from the main menu: pending ones, soonest first. */
    fun showList(activity: Activity) {
        val list = Reminders.all(activity)
        if (list.isEmpty()) {
            AlertDialog.Builder(activity)
                .setCustomTitle(Dialogs.title(activity, activity.getString(R.string.reminders)))
                .setMessage(R.string.reminders_none)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        val labels = list.map { r ->
            val what = r.text.ifBlank { activity.getString(R.string.remind_notif_chat) }
            "${whenText(activity, r.at)}\n${r.title}: ${what.take(60)}"
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setCustomTitle(Dialogs.title(activity, activity.getString(R.string.reminders)))
            .setItems(labels) { _, w -> itemMenu(activity, list[w]) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun itemMenu(activity: Activity, r: Reminders.Reminder) {
        val items = arrayOf(
            activity.getString(R.string.remind_open_chat),
            activity.getString(R.string.remind_cancel)
        )
        AlertDialog.Builder(activity)
            .setCustomTitle(Dialogs.title(activity, whenText(activity, r.at)))
            .setItems(items) { _, w ->
                when (w) {
                    0 -> activity.startActivity(Reminders.openIntent(activity, r))
                    1 -> {
                        Reminders.cancel(activity, r.id)
                        Toast.makeText(activity, R.string.remind_cancelled, Toast.LENGTH_SHORT).show()
                        showList(activity)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> showList(activity) }
            .show()
    }

    private fun atClock(daysAhead: Int, hour: Int): Long = Calendar.getInstance().apply {
        add(Calendar.DAY_OF_YEAR, daysAhead)
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun timeText(activity: Activity, at: Long): String =
        DateFormat.getTimeFormat(activity).format(java.util.Date(at))

    /** "Today 6:00 PM", "Tomorrow 9:00 AM", else "Mon, Dec 7 9:00 AM". */
    fun whenText(activity: Activity, at: Long): String {
        val time = timeText(activity, at)
        return when {
            DateUtils.isToday(at) -> activity.getString(R.string.remind_today_fmt, time)
            DateUtils.isToday(at - DateUtils.DAY_IN_MILLIS) ->
                activity.getString(R.string.remind_tomorrow_fmt, time)
            else -> DateUtils.formatDateTime(activity, at,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or
                    DateUtils.FORMAT_ABBREV_ALL) + " " + time
        }
    }
}
