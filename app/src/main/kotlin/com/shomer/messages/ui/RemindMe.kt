package com.shomer.messages.ui

import android.app.Activity
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.shomer.messages.R
import com.shomer.messages.util.Reminders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.util.Calendar

/**
 * Key-friendly "Remind me" chooser and the "Reminders" list (main menu).
 * One plain list each, so UP/DOWN + OK is all it takes on a flip phone.
 */
object RemindMe {

    /** Ask when, then save the reminder. messageId = -1 for the whole chat. */
    fun pick(activity: ComponentActivity, convoId: Long, messageId: Long) {
        val now = Calendar.getInstance()
        val choices = ArrayList<Pair<String, () -> Unit>>()
        val save: (Long) -> Unit = { at ->
            activity.lifecycleScope.launch {
                val result = Reminders.add(activity, convoId, messageId, at)
                val notice = when (result) {
                    Reminders.SaveResult.SCHEDULED -> {
                        val confirmed = activity.getString(R.string.remind_set_fmt, whenText(activity, at))
                        if (com.shomer.messages.util.AlarmTiming.isExactAvailable(activity)) confirmed
                        else "$confirmed\n${activity.getString(R.string.sched_inexact_warning)}"
                    }
                    Reminders.SaveResult.PENDING -> activity.getString(R.string.remind_saved_registration_pending)
                    Reminders.SaveResult.STORAGE_UNCONFIRMED -> activity.getString(R.string.remind_storage_unconfirmed)
                    Reminders.SaveResult.EXPIRED -> activity.getString(R.string.remind_time_expired)
                }
                if (!activity.isFinishing) Toast.makeText(activity, notice, Toast.LENGTH_LONG).show()
            }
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
        val exact = com.shomer.messages.util.AlarmTiming.isExactAvailable(activity)
        val title = activity.getString(R.string.remind_me).let {
            if (exact) it else "$it\n${activity.getString(R.string.sched_inexact_warning)}"
        }
        GreenKeyFrameworkAlertBuilder(activity)
            .setCustomTitle(Dialogs.title(activity, title))
            .setItems(choices.map { it.first }.toTypedArray()) { _, w -> choices[w].second() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** "Reminders" from the main menu: pending ones, soonest first. */
    internal fun showList(activity: ComponentActivity, request: ReminderListRequest) {
        fun screenStarted() = !activity.isFinishing && !activity.isDestroyed &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if (!screenStarted()) return
        val owner = request.begin()
        val job = activity.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                loadList(activity, request) { request.canPresent(owner, screenStarted()) }
            } finally {
                request.finish(owner)
            }
        }
        request.attach(owner) { job.cancel() }
        job.start()
    }

    private suspend fun loadList(
        activity: ComponentActivity,
        request: ReminderListRequest,
        canPresent: () -> Boolean
    ) {
        val list = withContext(Dispatchers.IO) { runCatching { Reminders.all(activity) }.getOrNull() }
        if (!canPresent()) return
        if (list == null) {
            Toast.makeText(activity, R.string.remind_storage_unconfirmed, Toast.LENGTH_LONG).show()
            return
        }
        val title = Dialogs.title(activity, activity.getString(R.string.reminders))
        if (list.isEmpty()) {
            GreenKeyFrameworkAlertBuilder(activity).setCustomTitle(title)
                .setMessage(R.string.reminders_none)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        val now = System.currentTimeMillis()
        val labels = list.map { r ->
            val preview = previewOrNull(activity, r)
            val time = whenText(activity, r.at)
            val whenLabel = when {
                r.at <= now -> activity.getString(R.string.remind_overdue_fmt, time)
                r.registrationPending -> activity.getString(R.string.remind_waiting_alarm_fmt, time)
                else -> time
            }
            val detail = preview?.let { "${it.title}: ${it.text.take(60)}" }
                ?: activity.getString(R.string.remind_target_unavailable)
            "$whenLabel\n$detail"
        }.toTypedArray()
        if (!canPresent()) return
        GreenKeyFrameworkAlertBuilder(activity)
            .setCustomTitle(title)
            .setItems(labels) { _, w -> itemMenu(activity, request, list[w]) }
            .setNeutralButton(R.string.remind_overdue_help_button) { _, _ ->
                GreenKeyFrameworkAlertBuilder(activity)
                    .setMessage(R.string.remind_overdue_help)
                    .setPositiveButton(android.R.string.ok) { _, _ -> showList(activity, request) }
                    .show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun itemMenu(activity: ComponentActivity, request: ReminderListRequest, r: Reminders.Reminder) {
        val actions = mutableListOf<Pair<Int, () -> Unit>>()
        actions += R.string.remind_open_chat to {
            activity.lifecycleScope.launch {
                val opened = try {
                    Reminders.withVisibleTarget(activity, r) { ChatNavigation.open(activity, ChatNavigation.fromIntent(it)) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (!opened) {
                    Toast.makeText(activity, R.string.remind_target_unavailable, Toast.LENGTH_SHORT).show()
                    showList(activity, request)
                }
            }
        }
        if (r.at <= System.currentTimeMillis()) {
            actions += R.string.remind_retry to {
                activity.lifecycleScope.launch {
                    val posted = Reminders.fire(activity, r.id)
                    Toast.makeText(activity,
                        if (posted) R.string.remind_posted else R.string.remind_still_pending,
                        Toast.LENGTH_SHORT).show()
                    showList(activity, request)
                }
            }
        }
        if (r.registrationPending && r.at > System.currentTimeMillis()) {
            actions += R.string.remind_retry_schedule to {
                activity.lifecycleScope.launch {
                    val registered = Reminders.retryRegistration(activity, r.id)
                    Toast.makeText(activity,
                        if (registered) R.string.remind_registration_restored else R.string.remind_saved_registration_pending,
                        Toast.LENGTH_SHORT).show()
                    showList(activity, request)
                }
            }
        }
        actions += R.string.remind_cancel to {
            activity.lifecycleScope.launch {
                val cancelled = try {
                    Reminders.cancel(activity, r.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                Toast.makeText(activity, if (cancelled) R.string.remind_cancelled
                    else R.string.remind_cancel_unconfirmed, Toast.LENGTH_SHORT).show()
                showList(activity, request)
            }
        }
        val returnToList = {
            showList(activity, request)
        }
        GreenKeyFrameworkAlertBuilder(activity)
            .setCustomTitle(Dialogs.title(activity, whenText(activity, r.at)))
            .setItems(actions.map { activity.getString(it.first) }.toTypedArray()) { _, w -> actions[w].second() }
            .setNegativeButton(android.R.string.cancel) { _, _ -> returnToList() }
            .setOnCancelListener { returnToList() }
            .show()
    }

    private suspend fun previewOrNull(activity: Activity, r: Reminders.Reminder): Reminders.Preview? =
        try {
            Reminders.visiblePreview(activity, r)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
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
        val tomorrow = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) }
        val date = Calendar.getInstance().apply { timeInMillis = at }
        return when {
            DateUtils.isToday(at) -> activity.getString(R.string.remind_today_fmt, time)
            date.get(Calendar.YEAR) == tomorrow.get(Calendar.YEAR) &&
                date.get(Calendar.DAY_OF_YEAR) == tomorrow.get(Calendar.DAY_OF_YEAR) ->
                activity.getString(R.string.remind_tomorrow_fmt, time)
            else -> DateUtils.formatDateTime(activity, at,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or
                    DateUtils.FORMAT_ABBREV_ALL) + " " + time
        }
    }
}
