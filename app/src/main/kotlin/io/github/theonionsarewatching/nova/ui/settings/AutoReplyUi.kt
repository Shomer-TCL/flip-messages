package io.github.theonionsarewatching.nova.ui.settings

import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import io.github.theonionsarewatching.nova.R
import io.github.theonionsarewatching.nova.ui.BaseActivity
import io.github.theonionsarewatching.nova.util.AutoReply
import io.github.theonionsarewatching.nova.util.Prefs

/**
 * Auto-reply schedule manager. Dialogs rather than a dedicated activity: the
 * schedule list is short, each entry is one line, and dialogs keep D-pad
 * focus in one place.
 */
object AutoReplyUi {

    fun showManager(activity: BaseActivity) {
        fun open() {
            val list = AutoReply.parseSchedules(Prefs.get(activity))
            val rows = list.map { it.label() }.toTypedArray() +
                activity.getString(R.string.ar_sched_add)
            AlertDialog.Builder(activity)
                .setTitle(R.string.ar_schedules)
                .setItems(rows) { _, which ->
                    if (which == list.size) editDialog(activity, -1) { open() }
                    else pickDialog(activity, which) { open() }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        open()
    }

    private fun pickDialog(activity: BaseActivity, idx: Int, onDone: () -> Unit) {
        AlertDialog.Builder(activity)
            .setItems(arrayOf(
                activity.getString(R.string.ar_sched_edit),
                activity.getString(R.string.ar_sched_delete)
            )) { _, w ->
                if (w == 0) {
                    editDialog(activity, idx, onDone)
                } else {
                    val p = Prefs.get(activity)
                    val list = AutoReply.parseSchedules(p).toMutableList()
                    if (idx in list.indices) list.removeAt(idx)
                    AutoReply.writeSchedules(p, list)
                    onDone()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun field(activity: BaseActivity, hint: String, value: String): EditText =
        EditText(activity).apply {
            this.hint = hint
            setText(value)
            setSingleLine(true)
        }

    /** "all"/blank = every day; "weekdays", "weekends", or digits 0-6 (Sun=0). */
    private fun parseDays(raw: String): Set<Int>? {
        val s = raw.trim().lowercase()
        if (s.isEmpty() || s == "all") return null
        if (s.startsWith("weekd")) return setOf(1, 2, 3, 4, 5)
        if (s.startsWith("weekend")) return setOf(0, 6)
        val days = s.split(",").mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 0..6 }.toSet()
        return days.ifEmpty { null }
    }

    private fun editDialog(activity: BaseActivity, idx: Int, onDone: () -> Unit) {
        val p = Prefs.get(activity)
        val list = AutoReply.parseSchedules(p).toMutableList()
        val cur = list.getOrNull(idx)
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, 0)
        }
        val start = field(activity, activity.getString(R.string.ar_sched_start_hint),
            cur?.let { AutoReply.fmt(it.startMin) } ?: "10:00")
        val end = field(activity, activity.getString(R.string.ar_sched_end_hint),
            cur?.let { AutoReply.fmt(it.endMin) } ?: "14:00")
        val days = field(activity, activity.getString(R.string.ar_sched_days_hint),
            when (val d = cur?.days) {
                null -> "all"
                else -> d.sorted().joinToString(",")
            })
        val msg = EditText(activity).apply {
            hint = activity.getString(R.string.ar_sched_msg_hint)
            setText(cur?.message ?: "")
            setSingleLine(false)
            minLines = 2
        }
        box.addView(start)
        box.addView(end)
        box.addView(days)
        box.addView(msg)
        AlertDialog.Builder(activity)
            .setTitle(if (idx < 0) R.string.ar_sched_add else R.string.ar_sched_edit)
            .setView(box)
            .setPositiveButton(R.string.save) { _, _ ->
                val s = AutoReply.parseTime(start.text.toString())
                val e = AutoReply.parseTime(end.text.toString())
                val m = msg.text.toString().trim()
                val d = parseDays(days.text.toString())
                if (s == null || e == null || m.isEmpty()) {
                    Toast.makeText(activity, R.string.ar_sched_invalid,
                        Toast.LENGTH_LONG).show()
                } else {
                    val sch = AutoReply.Schedule(s, e, d, m)
                    if (idx in list.indices) list[idx] = sch else list.add(sch)
                    AutoReply.writeSchedules(p, list)
                    onDone()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
