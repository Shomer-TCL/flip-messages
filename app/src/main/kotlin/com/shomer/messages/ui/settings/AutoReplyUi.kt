package com.shomer.messages.ui.settings

import android.content.DialogInterface
import android.text.InputType
import android.text.format.DateFormat
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import com.shomer.messages.R
import com.shomer.messages.dpad.Dpad
import com.shomer.messages.ui.BaseActivity
import com.shomer.messages.ui.Dialogs
import com.shomer.messages.ui.DsmsAlertBuilder
import com.shomer.messages.ui.DsmsFrameworkAlertBuilder
import com.shomer.messages.ui.DsmsToast
import com.shomer.messages.ui.ThemeUtils
import com.shomer.messages.ui.scheduleStepperIncreases
import com.shomer.messages.util.AutoReplyDate
import com.shomer.messages.util.AutoReplyRepeat
import com.shomer.messages.util.AutoReplySchedule
import com.shomer.messages.util.AutoReplyScheduleDraft
import com.shomer.messages.util.AutoReplyScheduleStore
import com.shomer.messages.util.Prefs
import java.text.DateFormatSymbols
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/** Native, list-based editor for a 240×320 keypad. Times and dates are
 * selected, never parsed from an input field. Only the reply itself is typed.
 * Each sub-dialog returns to the same editor row and changes a local draft;
 * only the explicit Save row writes settings. */
object AutoReplyUi {
    fun showManager(activity: BaseActivity) = Manager(activity).open()

    private enum class Field { REPEAT, DAYS, DATE, MONTHLY_DAY, START, END, MESSAGE, SAVE, DELETE }
    private data class Choice(val text: String, val action: () -> Unit)
    private data class EditorRow(val field: Field, val label: String, val action: () -> Unit)
    private data class Step(val label: String, val value: () -> String, val change: (Int) -> Unit)

    private class Manager(private val activity: BaseActivity) {
        private val prefs = Prefs.get(activity)
        private val utc = TimeZone.getTimeZone("UTC")
        private val repeatKinds = listOf(AutoReplyRepeat.DAILY, AutoReplyRepeat.WEEKLY,
            AutoReplyRepeat.ONCE, AutoReplyRepeat.MONTHLY)

        private fun g(id: Int, vararg args: Any) = activity.getString(id, *args)
        private fun alive() = !activity.isFinishing && !activity.isDestroyed && !activity.isChangingConfigurations &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        private fun toast(id: Int) = DsmsToast.makeText(activity, id, Toast.LENGTH_LONG).show()

        private fun choose(title: String, options: List<Choice>, selected: Int = 0, cancelled: () -> Unit = {}) {
            if (!alive() || options.isEmpty()) return
            var chosen: Int? = null
            val dialog = DsmsFrameworkAlertBuilder(activity)
                .setCustomTitle(Dialogs.title(activity, title))
                .setItems(options.map { it.text }.toTypedArray()) { _, which -> chosen = which }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            dialog.window?.decorView?.setTag(R.id.dsms_default_row, selected.coerceIn(options.indices))
            dialog.setOnDismissListener {
                // Wait for the old window to leave before opening its successor.
                if (alive()) chosen?.let { options[it].action() } ?: cancelled()
            }
        }

        private fun notice(text: String, after: () -> Unit) {
            if (!alive()) return
            val dialog = DsmsAlertBuilder(activity)
                .setCustomTitle(Dialogs.title(activity, g(R.string.ar_schedules)))
                .setView(Dialogs.scrollableMessageText(activity, text))
                .setPositiveButton(android.R.string.ok, null).show()
            dialog.setOnDismissListener { if (alive()) after() }
        }

        fun open(selected: Int = 0) {
            val snapshot = AutoReplyScheduleStore.read(prefs.arSchedulesJson)
            if (!snapshot.validDocument) {
                notice(g(R.string.ar_sched_bad_storage)) {}
                return
            }
            val options = ArrayList<Choice>()
            options += Choice(g(R.string.ar_sched_add)) {
                val today = AutoReplyDate.from(AutoReplyDate.localCalendar())
                edit(snapshot, null, AutoReplyScheduleDraft.from(null, today), Field.REPEAT)
            }
            snapshot.entries.forEach { entry ->
                options += Choice(scheduleSummary(entry.schedule)) {
                    edit(snapshot, entry.index, AutoReplyScheduleDraft.from(entry.schedule,
                        AutoReplyDate.from(AutoReplyDate.localCalendar())), Field.REPEAT)
                }
            }
            if (snapshot.unreadable > 0) options += Choice(g(R.string.ar_sched_unreadable, snapshot.unreadable)) {
                notice(g(R.string.ar_sched_bad_rows)) { open(selected) }
            }
            options += Choice(g(R.string.ar_sched_help)) {
                notice(g(R.string.ar_sched_help_text)) { open(selected) }
            }
            choose(g(R.string.ar_schedules), options, selected)
        }

        private fun repeatName(repeat: AutoReplyRepeat) = g(when (repeat) {
            AutoReplyRepeat.DAILY -> R.string.ar_sched_daily
            AutoReplyRepeat.WEEKLY -> R.string.ar_sched_weekly
            AutoReplyRepeat.ONCE -> R.string.ar_sched_once
            AutoReplyRepeat.MONTHLY -> R.string.ar_sched_monthly
        })

        private fun daysText(days: Set<Int>): String {
            val names = DateFormatSymbols.getInstance(Locale.getDefault()).shortWeekdays
            return days.sorted().joinToString(", ") { names[it + 1] }.ifBlank { g(R.string.ar_sched_no_days) }
        }

        private fun dayOfMonthText(day: Int): String =
            if (day == AutoReplySchedule.LAST_DAY) g(R.string.ar_sched_last_day)
            else g(R.string.ar_sched_monthly_day_number, day)

        private fun formatDate(date: AutoReplyDate): String =
            DateFormat.getMediumDateFormat(activity).apply {
                calendar = GregorianCalendar(utc, Locale.getDefault()).apply { gregorianChange = Date(Long.MIN_VALUE) }
                timeZone = utc
            }.format(Date(date.asUtcMillis()))

        private fun formatTime(minute: Int): String =
            DateFormat.getTimeFormat(activity).apply { timeZone = utc }.format(Date(minute * 60_000L))

        private fun range(start: Int, end: Int): String = when {
            start == end -> g(R.string.ar_sched_one_minute, formatTime(start))
            start > end -> g(R.string.ar_sched_overnight_range, formatTime(start), formatTime(end))
            else -> g(R.string.ar_sched_range, formatTime(start), formatTime(end))
        }

        private fun recurrenceSummary(schedule: AutoReplySchedule): String = when (schedule.repeat) {
            AutoReplyRepeat.DAILY -> repeatName(schedule.repeat)
            AutoReplyRepeat.WEEKLY -> daysText(schedule.days)
            AutoReplyRepeat.ONCE -> formatDate(requireNotNull(schedule.date))
            AutoReplyRepeat.MONTHLY -> g(R.string.ar_sched_repeat_monthly_summary,
                dayOfMonthText(requireNotNull(schedule.monthlyDay)))
        }

        private fun preview(text: String): String {
            val clean = text.replace(Regex("\\s+"), " ").trim()
            return when {
                clean.isEmpty() -> g(R.string.ar_sched_no_message)
                clean.length <= 52 -> clean
                else -> clean.take(52) + "…"
            }
        }

        private fun scheduleSummary(schedule: AutoReplySchedule): String {
            val now = AutoReplyDate.localCalendar()
            val expired = schedule.hasEnded(AutoReplyDate.from(now), now.get(Calendar.HOUR_OF_DAY) * 60 +
                now.get(Calendar.MINUTE))
            val recurrence = recurrenceSummary(schedule) + if (expired) " · " + g(R.string.ar_sched_ended) else ""
            return "$recurrence · " + range(schedule.startMin, schedule.endMin) + "\n" + preview(schedule.message)
        }

        private fun edit(snapshot: AutoReplyScheduleStore.Snapshot, index: Int?,
                         draft: AutoReplyScheduleDraft, focused: Field) {
            if (!alive()) return
            fun backTo(field: Field) { edit(snapshot, index, draft, field) }
            val rows = ArrayList<EditorRow>()
            fun row(field: Field, id: Int, value: String, action: () -> Unit) {
                rows += EditorRow(field, g(R.string.ar_sched_row_fmt, g(id), value), action)
            }
            row(Field.REPEAT, R.string.ar_sched_repeat, repeatName(draft.repeat)) {
                choose(g(R.string.ar_sched_repeat), repeatKinds.map { kind ->
                    Choice(repeatName(kind)) {
                        when (kind) {
                            AutoReplyRepeat.DAILY -> { draft.repeat = kind; backTo(Field.REPEAT) }
                            AutoReplyRepeat.WEEKLY -> pickDays(draft.days, { backTo(Field.REPEAT) }) {
                                draft.repeat = kind
                                draft.days = it
                                backTo(Field.DAYS)
                            }
                            AutoReplyRepeat.ONCE -> pickDate(draft.date, { backTo(Field.REPEAT) }) {
                                draft.repeat = kind
                                draft.date = it
                                backTo(Field.DATE)
                            }
                            AutoReplyRepeat.MONTHLY -> pickMonthDay(draft.monthlyDay, { backTo(Field.REPEAT) }) {
                                draft.repeat = kind
                                draft.monthlyDay = it
                                backTo(Field.MONTHLY_DAY)
                            }
                        }
                    }
                }, repeatKinds.indexOf(draft.repeat)) { backTo(Field.REPEAT) }
            }
            when (draft.repeat) {
                AutoReplyRepeat.WEEKLY -> row(Field.DAYS, R.string.ar_sched_days, daysText(draft.days)) {
                    pickDays(draft.days, { backTo(Field.DAYS) }) { draft.days = it; backTo(Field.DAYS) }
                }
                AutoReplyRepeat.ONCE -> row(Field.DATE, R.string.ar_sched_date, formatDate(draft.date)) {
                    pickDate(draft.date, { backTo(Field.DATE) }) { draft.date = it; backTo(Field.DATE) }
                }
                AutoReplyRepeat.MONTHLY -> row(Field.MONTHLY_DAY, R.string.ar_sched_month_day, dayOfMonthText(draft.monthlyDay)) {
                    pickMonthDay(draft.monthlyDay, { backTo(Field.MONTHLY_DAY) }) {
                        draft.monthlyDay = it; backTo(Field.MONTHLY_DAY)
                    }
                }
                AutoReplyRepeat.DAILY -> Unit
            }
            row(Field.START, R.string.ar_sched_start, formatTime(draft.startMin)) {
                pickTime(R.string.ar_sched_start, draft.startMin, { backTo(Field.START) }) {
                    draft.startMin = it; backTo(Field.START)
                }
            }
            row(Field.END, R.string.ar_sched_end,
                formatTime(draft.endMin) + if (draft.startMin > draft.endMin) " · " + g(R.string.ar_sched_next_day) else "") {
                pickTime(R.string.ar_sched_end, draft.endMin, { backTo(Field.END) }) {
                    draft.endMin = it; backTo(Field.END)
                }
            }
            row(Field.MESSAGE, R.string.ar_sched_message, preview(draft.message)) {
                pickMessage(draft.message, { backTo(Field.MESSAGE) }) { draft.message = it; backTo(Field.MESSAGE) }
            }
            rows += EditorRow(Field.SAVE, g(R.string.save)) {
                val next = draft.toSchedule()
                val now = AutoReplyDate.localCalendar()
                val minute = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
                when {
                    draft.message.isBlank() -> { toast(R.string.ar_sched_need_message); backTo(Field.MESSAGE) }
                    draft.repeat == AutoReplyRepeat.WEEKLY && draft.days.isEmpty() -> {
                        toast(R.string.ar_sched_need_days); backTo(Field.DAYS)
                    }
                    next == null -> { toast(R.string.ar_sched_invalid); backTo(focused) }
                    next.hasEnded(AutoReplyDate.from(now), minute) -> {
                        toast(R.string.ar_sched_past_date); backTo(Field.DATE)
                    }
                    else -> persist(snapshot, index, next)
                }
            }
            if (index != null) rows += EditorRow(Field.DELETE, g(R.string.ar_sched_delete)) {
                var confirmed = false
                val dialog = DsmsAlertBuilder(activity).destructive()
                    .setTitle(R.string.ar_sched_delete)
                    .setMessage(R.string.ar_sched_delete_confirm)
                    .setPositiveButton(R.string.ar_sched_delete) { _, _ -> confirmed = true }
                    .setNegativeButton(android.R.string.cancel, null).show()
                dialog.setOnDismissListener {
                    if (alive()) {
                        if (confirmed) persist(snapshot, index, null) else backTo(Field.DELETE)
                    }
                }
            }
            choose(g(if (index == null) R.string.ar_sched_add else R.string.ar_sched_edit),
                rows.map { Choice(it.label, it.action) },
                rows.indexOfFirst { it.field == focused }.coerceAtLeast(0)) { open() }
        }

        private fun persist(snapshot: AutoReplyScheduleStore.Snapshot, index: Int?, next: AutoReplySchedule?) {
            if (prefs.arSchedulesJson != snapshot.raw) {
                toast(R.string.ar_sched_changed)
                open()
                return
            }
            val replacement = snapshot.replace(index, next)
            if (replacement == null) {
                toast(R.string.ar_sched_save_failed)
                open()
                return
            }
            // Keep old/unknown rows, and report a failed durable preference write.
            val saved = runCatching { prefs.sp.edit().putString("ar_schedules", replacement).commit() }
                .getOrDefault(false)
            if (!saved) {
                // A failed SharedPreferences disk commit can still mutate its
                // in-memory value. Restore the previous exact document if ours
                // is still present, rather than executing an unsaved rule.
                if (prefs.arSchedulesJson == replacement)
                    runCatching { prefs.sp.edit().putString("ar_schedules", snapshot.raw).commit() }
                toast(R.string.ar_sched_save_failed)
            }
            val listPosition = if (index == null) snapshot.entries.size + 1
                else snapshot.entries.indexOfFirst { it.index == index } + 1
            open(listPosition.coerceAtLeast(0))
        }

        private fun pickDays(initial: Set<Int>, cancelled: () -> Unit, picked: (Set<Int>) -> Unit) {
            val names = DateFormatSymbols.getInstance(Locale.getDefault()).weekdays
            val selected = BooleanArray(7) { it in initial }
            var result: Set<Int>? = null
            val dialog = DsmsFrameworkAlertBuilder(activity)
                .setCustomTitle(Dialogs.title(activity, g(R.string.ar_sched_days)))
                .setMultiChoiceItems(Array(7) { names[it + 1] }, selected) { _, index, on -> selected[index] = on }
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel, null).show()
            dialog.window?.decorView?.setTag(R.id.dsms_default_row, initial.minOrNull() ?: 0)
            val ok = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            val list = dialog.listView
            if (list.id == View.NO_ID) list.id = View.generateViewId()
            list.nextFocusDownId = ok.id
            ok.nextFocusUpId = list.id
            list.setOnKeyListener { _, code, event ->
                if (code == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN &&
                    list.selectedItemPosition == selected.lastIndex) ok.requestFocus() else false
            }
            ok.setOnClickListener {
                val days = selected.indices.filter { selected[it] }.toSet()
                if (days.isEmpty()) toast(R.string.ar_sched_need_days)
                else {
                    result = days
                    dialog.dismiss()
                }
            }
            dialog.setOnDismissListener { if (alive()) result?.let(picked) ?: cancelled() }
        }

        private fun pickTime(title: Int, initial: Int, cancelled: () -> Unit, picked: (Int) -> Unit) {
            var minute = initial
            val is24 = DateFormat.is24HourFormat(activity)
            val steps = ArrayList<Step>()
            fun wrap(value: Int, period: Int) = ((value % period) + period) % period
            steps += Step(g(R.string.sched_hour), {
                val hour = minute / 60
                if (is24) String.format(Locale.getDefault(), "%02d", hour)
                else (if (hour % 12 == 0) 12 else hour % 12).toString()
            }) { delta -> minute = wrap(minute / 60 + delta, 24) * 60 + minute % 60 }
            steps += Step(g(R.string.sched_min), { String.format(Locale.getDefault(), "%02d", minute % 60) }) { delta ->
                minute = minute / 60 * 60 + wrap(minute % 60 + delta, 60)
            }
            if (!is24) steps += Step(g(R.string.sched_ampm), {
                g(if (minute < 12 * 60) R.string.sched_am else R.string.sched_pm)
            }) { minute = wrap(minute + 12 * 60, 24 * 60) }
            showStepper(g(title), steps, { formatTime(minute) }, cancelled) { picked(minute) }
        }

        private fun pickDate(initial: AutoReplyDate, cancelled: () -> Unit, picked: (AutoReplyDate) -> Unit) {
            var date = initial
            val months = DateFormatSymbols.getInstance(Locale.getDefault()).shortMonths
            val steps = listOf(
                Step(g(R.string.sched_year), { date.year.toString() }) { date = date.shiftYear(it) },
                Step(g(R.string.sched_month), { months[date.month - 1] }) { date = date.shiftMonth(it) },
                Step(g(R.string.sched_day), { date.day.toString() }) { date = date.shiftDay(it) })
            showStepper(g(R.string.ar_sched_date), steps, { formatDate(date) }, cancelled) { picked(date) }
        }

        private fun pickMonthDay(initial: Int, cancelled: () -> Unit, picked: (Int) -> Unit) {
            var day = initial
            val options = (1..31).toList() + AutoReplySchedule.LAST_DAY
            val step = Step(g(R.string.sched_day), { dayOfMonthText(day) }) { delta ->
                day = options[(options.indexOf(day) + delta + options.size) % options.size]
            }
            showStepper(g(R.string.ar_sched_month_day), listOf(step), {
                g(R.string.ar_sched_monthly_explanation)
            }, cancelled) { picked(day) }
        }

        /** Focusable full-width rows; vertical focus changes field, physical
         * horizontal arrows change its displayed value. OK on a field or on
         * the confirmation button applies the choice. Neither arrow nor
         * touch changes the settings before the enclosing editor is saved. */
        private fun showStepper(title: String, steps: List<Step>, summary: () -> String,
                                cancelled: () -> Unit, picked: () -> Unit) {
            val dp = { value: Int -> ThemeUtils.dp(activity, value) }
            val column = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(2), dp(8), dp(4))
            }
            val summaryView = TextView(activity).apply {
                gravity = Gravity.CENTER
                textSize = 15f
                setPadding(dp(2), dp(3), dp(2), dp(4))
            }
            column.addView(summaryView)
            val rows = ArrayList<View>()
            val refreshers = ArrayList<() -> Unit>()
            val refresh = {
                refreshers.forEach { it() }
                summaryView.text = summary()
            }
            var accepted = false
            var accept: () -> Unit = {}
            data class Press(val code: Int, val device: Int, val source: Int, val down: Long)
            for (step in steps) {
                val row = LinearLayout(activity).apply {
                    id = View.generateViewId()
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isFocusable = true
                    isFocusableInTouchMode = true
                    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    setPadding(dp(5), dp(8), dp(5), dp(8))
                }
                row.addView(TextView(activity).apply {
                    text = step.label
                    textSize = 15f
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                })
                val minus = TextView(activity).apply {
                    text = "‹"
                    textSize = 20f
                    setPadding(dp(5), 0, dp(5), 0)
                    setOnClickListener { step.change(-1); refresh() }
                    isFocusable = false
                }
                val value = TextView(activity).apply {
                    textSize = 15f
                    minWidth = dp(38)
                    gravity = Gravity.CENTER
                    maxLines = 2
                }
                val plus = TextView(activity).apply {
                    text = "›"
                    textSize = 20f
                    setPadding(dp(5), 0, dp(5), 0)
                    setOnClickListener { step.change(1); refresh() }
                    isFocusable = false
                }
                row.addView(minus)
                row.addView(value)
                row.addView(plus)
                ThemeUtils.applyDialogRowFocusGroup(row)
                var armed: Press? = null
                row.setOnFocusChangeListener { _, focused -> if (!focused) armed = null }
                row.setOnKeyListener { _, code, event ->
                    val right = when (code) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> false
                        KeyEvent.KEYCODE_DPAD_RIGHT -> true
                        else -> null
                    }
                    if (right != null) {
                        armed = null
                        if (event.action == KeyEvent.ACTION_DOWN && !event.isCanceled) {
                            val increase = scheduleStepperIncreases(right, row.layoutDirection == View.LAYOUT_DIRECTION_RTL)
                            step.change(if (increase) 1 else -1)
                            refresh()
                        }
                        true
                    } else if (Dpad.isOk(code)) {
                        val press = Press(code, event.deviceId, event.source, event.downTime)
                        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                            armed = press.takeIf { row.hasFocus() && row.hasWindowFocus() && !event.isCanceled }
                        } else if (event.action == KeyEvent.ACTION_UP) {
                            val old = armed
                            armed = null
                            if (old == press && row.hasFocus() && row.hasWindowFocus() && !event.isCanceled) accept()
                        }
                        true
                    } else {
                        if (event.action == KeyEvent.ACTION_DOWN) armed = null
                        false
                    }
                }
                row.viewTreeObserver.addOnWindowFocusChangeListener { focused -> if (!focused) armed = null }
                refreshers += {
                    value.text = step.value()
                    row.contentDescription = g(R.string.ar_sched_row_fmt, step.label, step.value())
                }
                column.addView(row)
                rows += row
            }
            column.addView(TextView(activity).apply {
                gravity = Gravity.CENTER
                textSize = 12f
                text = g(R.string.ar_sched_stepper_hint)
                setPadding(0, dp(2), 0, 0)
            })
            refresh()
            val scroll = ScrollView(activity).apply {
                isFocusable = false
                descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                addView(column)
            }
            val dialog = DsmsFrameworkAlertBuilder(activity)
                .setCustomTitle(Dialogs.title(activity, title)).setView(scroll)
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel, null).show()
            accept = {
                if (!accepted && dialog.isShowing) {
                    accepted = true
                    dialog.dismiss()
                }
            }
            val ok = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            ok.setOnClickListener { accept() }
            rows.forEachIndexed { i, row ->
                if (i > 0) row.nextFocusUpId = rows[i - 1].id
                row.nextFocusDownId = rows.getOrNull(i + 1)?.id ?: ok.id
            }
            rows.lastOrNull()?.let { ok.nextFocusUpId = it.id }
            rows.firstOrNull()?.requestFocus()
            dialog.setOnDismissListener { if (alive()) if (accepted) picked() else cancelled() }
        }

        private fun pickMessage(initial: String, cancelled: () -> Unit, picked: (String) -> Unit) {
            val input = EditText(activity).apply {
                hint = g(R.string.ar_sched_msg_hint)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                minLines = 3
                maxLines = 6
                setText(initial)
                setSelection(text.length)
            }
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ThemeUtils.dp(activity, 12), ThemeUtils.dp(activity, 6), ThemeUtils.dp(activity, 12), 0)
                addView(input)
            }
            var value: String? = null
            val dialog = DsmsFrameworkAlertBuilder(activity)
                .setCustomTitle(Dialogs.title(activity, g(R.string.ar_sched_message)))
                .setView(box)
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel, null).show()
            val ok = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            ok.setOnClickListener { value = input.text.toString(); dialog.dismiss() }
            input.id = View.generateViewId()
            input.nextFocusDownId = ok.id
            ok.nextFocusUpId = input.id
            // Down at the bottom of multiline text must reach OK even if the
            // input method would otherwise keep the caret there.
            input.setOnKeyListener { _, code, event ->
                if (code != KeyEvent.KEYCODE_DPAD_DOWN || event.action != KeyEvent.ACTION_DOWN) false
                else {
                    val textLayout = input.layout
                    val cursor = input.selectionEnd
                    if (textLayout != null && cursor >= 0 &&
                        textLayout.getLineForOffset(cursor) == textLayout.lineCount - 1) ok.requestFocus()
                    else false
                }
            }
            input.requestFocus()
            dialog.setOnDismissListener { if (alive()) value?.let(picked) ?: cancelled() }
        }
    }
}
