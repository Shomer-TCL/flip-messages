package io.github.theonionsarewatching.nova.ui

import android.app.Activity
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import io.github.theonionsarewatching.nova.R
import io.github.theonionsarewatching.nova.util.Prefs

/**
 * Quick replies: a user-editable list of canned messages offered on the
 * compose screens. Keypad typing is slow; this replaces most of it. The
 * picked reply drops into the text field at the cursor (it does not send),
 * so the user can still tweak it. Replies live in shared prefs as a JSON
 * array; deleting every entry is honored, the defaults only apply until
 * the list has been touched.
 */
object QuickReplies {

    private val DEFAULTS = listOf("On my way", "Call me", "Yes", "No", "Thanks", "OK")

    private fun list(activity: Activity): List<String> =
        Prefs.get(activity).quickReplies ?: DEFAULTS

    /** The picker: every saved reply, plus add and remove at the bottom. */
    fun showPicker(activity: Activity, onPick: (String) -> Unit) {
        val replies = list(activity)
        val items = ArrayList<Pair<String, () -> Unit>>()
        replies.forEach { r -> items += r to { onPick(r) } }
        items += activity.getString(R.string.qr_add) to { promptAdd(activity, onPick) }
        if (replies.isNotEmpty()) {
            items += activity.getString(R.string.qr_remove) to { promptRemove(activity) }
        }
        AlertDialog.Builder(activity)
            .setCustomTitle(Dialogs.title(activity, activity.getString(R.string.quick_reply)))
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .show()
    }

    private fun promptAdd(activity: Activity, onPick: (String) -> Unit) {
        val input = EditText(activity)
        AlertDialog.Builder(activity)
            .setCustomTitle(Dialogs.title(activity, activity.getString(R.string.qr_add)))
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) {
                    val list = list(activity).toMutableList()
                    if (!list.contains(text)) list.add(text)
                    Prefs.get(activity).setQuickReplies(list)
                    onPick(text)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun promptRemove(activity: Activity) {
        val replies = list(activity)
        AlertDialog.Builder(activity)
            .setCustomTitle(Dialogs.title(activity, activity.getString(R.string.qr_remove)))
            .setItems(replies.toTypedArray()) { _, which ->
                val list = replies.toMutableList()
                list.removeAt(which)
                Prefs.get(activity).setQuickReplies(list)
            }
            .show()
    }

    /** Drop the picked reply into the field at the cursor, space-separated. */
    fun insert(field: EditText, text: String) {
        val cur = field.text?.toString() ?: ""
        val at = field.selectionEnd.coerceIn(0, cur.length)
        val before = cur.substring(0, at)
        val after = cur.substring(at)
        val sep = when {
            before.isEmpty() -> ""
            before.endsWith(" ") || before.endsWith("\n") -> ""
            else -> " "
        }
        field.setText(before + sep + text + after)
        field.setSelection((before + sep + text).length)
    }
}
