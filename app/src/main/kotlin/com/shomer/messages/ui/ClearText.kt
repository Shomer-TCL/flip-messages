package com.shomer.messages.ui

import android.text.Editable
import android.text.TextWatcher
import android.widget.EditText
import android.widget.Toast
import com.shomer.messages.R

/**
 * "Clear text" for a message box: empties it in one go. Until something is
 * typed again the same place in the menu offers the text back.
 */
class ClearText(private val activity: BaseActivity, private val field: EditText, private val allowed: () -> Boolean) {
    private var cleared: Pair<String, Int>? = null

    init {
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { if (!s.isNullOrEmpty()) cleared = null }
        })
    }

    /** The menu entry that fits now, or none. */
    fun entry(): List<Pair<String, () -> Unit>> = when {
        !allowed() -> emptyList()
        !field.text.isNullOrEmpty() -> listOf(activity.getString(R.string.clear_text) to { clear() })
        cleared != null -> listOf(activity.getString(R.string.clear_text_undo) to { undo() })
        else -> emptyList()
    }

    private fun clear() {
        if (!allowed()) return
        val text = field.text?.toString().orEmpty()
        if (text.isEmpty()) return
        val cursor = field.selectionEnd.coerceIn(0, text.length)
        field.setText("")
        cleared = text to cursor
        DsmsToast.makeText(activity, R.string.clear_text_done, Toast.LENGTH_SHORT).show()
    }

    private fun undo() {
        val (text, cursor) = cleared ?: return
        if (!allowed() || !field.text.isNullOrEmpty()) return
        field.setText(text)
        field.setSelection(cursor.coerceAtMost(field.text?.length ?: 0))
    }
}
