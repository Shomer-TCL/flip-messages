package com.shomer.messages.ui

import android.app.Activity
import android.content.DialogInterface
import android.text.format.DateFormat
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.shomer.messages.R
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Schedule chooser built for D-pad phones, per spec:
 *  1) Today / Change date.
 *  2) Today -> time dialog: up/down moves between rows, LEFT/RIGHT adjusts the
 *     focused row (Hour, Minute; AM/PM row only on 12-hour phones).
 *  3) Change date -> date dialog: Year / Month / Day rows the same way, then
 *     the time dialog.
 * Rows are full-width lines inside a ScrollView — nothing clips on narrow
 * screens, and there are no spinner wheels to trap focus.
 */
object ScheduleTimePicker {

    fun show(
        activity: Activity,
        title: Int = R.string.schedule_send,
        confirm: Int = R.string.schedule_confirm,
        onCancelled: (() -> Unit)? = null,
        onPicked: (Long) -> Unit
    ) {
        var advanced = false
        DsmsFrameworkAlertBuilder(activity)
            .setCustomTitle(Dialogs.title(activity, activity.getString(title)))
            .setItems(
                arrayOf(
                    activity.getString(R.string.sched_today),
                    activity.getString(R.string.sched_change_date)
                )
            ) { _, which ->
                val zone = TimeZone.getDefault()
                val wall = ScheduleWallTime.seed(System.currentTimeMillis(), zone, todayOnly = which == 0)
                advanced = true
                when (which) {
                    0 -> timeDialog(activity, wall, zone, title, confirm, onCancelled, onPicked)
                    1 -> dateDialog(activity, wall, onCancelled) {
                        timeDialog(activity, wall, zone, title, confirm, onCancelled, onPicked)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { if (!advanced) onCancelled?.invoke() }
            .show()
    }

    /** A focusable value row. Physical D-pad direction follows the visible arrow. */
    private fun adjustRow(
        activity: Activity,
        label: String,
        value: () -> String,
        onDecrease: () -> Unit,
        onIncrease: () -> Unit,
        refreshAll: () -> Unit
    ): Pair<View, () -> Unit> {
        val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = false
            setPadding(dp(18), dp(10), dp(18), dp(10))
        }
        row.addView(TextView(activity).apply {
            text = label
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val decrease = TextView(activity).apply { text = "\u2039"; textSize = 20f; setPadding(dp(10), 0, dp(10), 0) }
        val valueView = TextView(activity).apply {
            textSize = 16f
            minWidth = dp(64)
            gravity = Gravity.CENTER
        }
        val increase = TextView(activity).apply { text = "\u203A"; textSize = 20f; setPadding(dp(10), 0, dp(10), 0) }
        row.addView(decrease); row.addView(valueView); row.addView(increase)

        ThemeUtils.applyDialogRowFocusGroup(row)
        row.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            val physicalRight = when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> false
                KeyEvent.KEYCODE_DPAD_RIGHT -> true
                else -> return@setOnKeyListener false
            }
            if (scheduleStepperIncreases(physicalRight, row.layoutDirection == View.LAYOUT_DIRECTION_RTL)) {
                onIncrease()
            } else {
                onDecrease()
            }
            refreshAll()
            true
        }
        decrease.setOnClickListener { onDecrease(); refreshAll() }
        increase.setOnClickListener { onIncrease(); refreshAll() }
        val refresh = { valueView.text = value() }
        return row to refresh
    }

    private fun buildDialog(
        activity: Activity,
        title: Int,
        rows: List<Pair<View, () -> Unit>>,
        summary: (() -> String)?,
        positiveLabel: Int,
        onCancelled: (() -> Unit)?,
        exactTimingSettings: Boolean = false,
        onPositive: () -> Boolean
    ): () -> Unit {
        val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        var summaryView: TextView? = null
        if (summary != null) {
            summaryView = TextView(activity).apply {
                textSize = 15f
                gravity = Gravity.CENTER
                setPadding(0, dp(4), 0, dp(8))
            }
            column.addView(summaryView)
        }
        for ((view, refresh) in rows) {
            column.addView(view)
            refresh()
        }
        val refreshSummary: () -> Unit = { summaryView?.text = summary?.invoke().orEmpty() }
        refreshSummary()
        val scroll = ScrollView(activity).apply { addView(column) }
        var advanced = false
        val builder = DsmsFrameworkAlertBuilder(activity)
            .setCustomTitle(Dialogs.title(activity, activity.getString(title)))
            .setView(scroll)
            .setPositiveButton(positiveLabel, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { if (!advanced) onCancelled?.invoke() }
        if (exactTimingSettings) builder.setNeutralButton(R.string.sched_exact_settings, null)
        val dialog = builder.show()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            if (onPositive()) {
                advanced = true
                dialog.dismiss()
            } else refreshSummary()
        }
        if (exactTimingSettings) {
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
                if (!com.shomer.messages.util.AlarmTiming.openSettings(activity)) {
                    DsmsToast.makeText(activity, R.string.sched_exact_settings_unavailable,
                        android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            dialog.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener { focused ->
                if (focused) refreshSummary()
            }
        }
        return refreshSummary
    }

    private fun timeDialog(
        activity: Activity, wall: ScheduleWallTime, zone: TimeZone, title: Int,
        confirm: Int, onCancelled: (() -> Unit)?, onPicked: (Long) -> Unit
    ) {
        val utc = TimeZone.getTimeZone("UTC")
        val is24 = DateFormat.is24HourFormat(activity)
        val fmtTime = DateFormat.getTimeFormat(activity).apply { timeZone = utc }
        val fmtDate = DateFormat.getMediumDateFormat(activity).apply { timeZone = utc }

        val rows = ArrayList<Pair<View, () -> Unit>>()
        var summaryRefresh: () -> Unit = {}
        val refreshAll: () -> Unit = { rows.forEach { it.second() }; summaryRefresh() }

        rows += adjustRow(activity, activity.getString(R.string.sched_hour),
            value = {
                if (is24) "%02d".format(wall.hour)
                else (if (wall.hour % 12 == 0) 12 else wall.hour % 12).toString()
            },
            onDecrease = { wall.shiftHour(-1) },
            onIncrease = { wall.shiftHour(1) },
            refreshAll = refreshAll)

        rows += adjustRow(activity, activity.getString(R.string.sched_min),
            value = { "%02d".format(wall.minute) },
            onDecrease = { wall.shiftMinute(-1) },
            onIncrease = { wall.shiftMinute(1) },
            refreshAll = refreshAll)

        if (!is24) {
            rows += adjustRow(activity, activity.getString(R.string.sched_ampm),
                value = { activity.getString(if (wall.hour < 12) R.string.sched_am else R.string.sched_pm) },
                onDecrease = { wall.toggleMeridiem() },
                onIncrease = { wall.toggleMeridiem() },
                refreshAll = refreshAll)
        }

        var selectedInstant: Long? = null
        var skipped = false
        val summaryFn: () -> String = {
            val date = Date(wall.localFieldsAsUtc)
            val local = activity.getString(R.string.schedule_summary_fmt, fmtDate.format(date), fmtTime.format(date))
            val candidates = wall.instants()
            val picked = candidates.firstOrNull { it > System.currentTimeMillis() }
            selectedInstant = picked
            skipped = candidates.isEmpty()
            val preview = when {
                skipped -> "$local\n${activity.getString(R.string.sched_dst_skipped)}"
                picked == null -> "$local\n${activity.getString(R.string.schedule_in_past)}"
                candidates.size > 1 -> {
                    val abbreviation = zone.getDisplayName(zone.inDaylightTime(Date(picked)), TimeZone.SHORT)
                    "$local ($abbreviation)"
                }
                else -> local
            }
            if (com.shomer.messages.util.AlarmTiming.isExactAvailable(activity)) preview
            else "$preview\n${activity.getString(R.string.sched_inexact_warning)}"
        }

        summaryRefresh = buildDialog(activity, title, rows, summaryFn, confirm, onCancelled,
            exactTimingSettings = !com.shomer.messages.util.AlarmTiming.isExactAvailable(activity)) {
            // Do not silently jump to the second DST occurrence if the previewed
            // first occurrence passed while the dialog was still open.
            val picked = selectedInstant
            if (picked == null || picked <= System.currentTimeMillis()) {
                DsmsToast.makeText(activity,
                    if (skipped) R.string.sched_dst_skipped else R.string.schedule_in_past,
                    android.widget.Toast.LENGTH_SHORT).show()
                false
            } else {
                onPicked(picked)
                true
            }
        }
    }

    private fun dateDialog(activity: Activity, wall: ScheduleWallTime, onCancelled: (() -> Unit)?, then: () -> Unit) {
        val utc = TimeZone.getTimeZone("UTC")
        val fmtDate = DateFormat.getLongDateFormat(activity).apply { timeZone = utc }
        val fmtMonth = java.text.SimpleDateFormat("MMM", Locale.getDefault()).apply { timeZone = utc }
        val rows = ArrayList<Pair<View, () -> Unit>>()
        var summaryRefresh: () -> Unit = {}
        val refreshAll: () -> Unit = { rows.forEach { it.second() }; summaryRefresh() }

        rows += adjustRow(activity, activity.getString(R.string.sched_year),
            value = { wall.year.toString() },
            onDecrease = { wall.shiftDate(Calendar.YEAR, -1) },
            onIncrease = { wall.shiftDate(Calendar.YEAR, 1) },
            refreshAll = refreshAll)

        rows += adjustRow(activity, activity.getString(R.string.sched_month),
            value = { fmtMonth.format(Date(wall.localFieldsAsUtc)) },
            onDecrease = { wall.shiftDate(Calendar.MONTH, -1) },
            onIncrease = { wall.shiftDate(Calendar.MONTH, 1) },
            refreshAll = refreshAll)

        rows += adjustRow(activity, activity.getString(R.string.sched_day),
            value = { wall.day.toString() },
            onDecrease = { wall.shiftDate(Calendar.DAY_OF_MONTH, -1) },
            onIncrease = { wall.shiftDate(Calendar.DAY_OF_MONTH, 1) },
            refreshAll = refreshAll)

        summaryRefresh = buildDialog(activity, R.string.sched_change_date, rows,
            { fmtDate.format(Date(wall.localFieldsAsUtc)) }, R.string.next, onCancelled) {
            then()
            true
        }
    }
}
