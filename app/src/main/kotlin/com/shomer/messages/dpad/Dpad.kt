package com.shomer.messages.dpad

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.KeyEvent
import android.view.View
import android.widget.AdapterView
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import com.shomer.messages.ui.ThemeUtils

/**
 * Small key helpers shared by the screens that don't already have their own
 * D-pad code (the chat list and the thread keep DpadScroller).
 */
object Dpad {

    /** Centre, Enter and keypad Enter all count as the OK key. */
    fun isOk(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            keyCode == KeyEvent.KEYCODE_ENTER ||
            keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER

    /**
     * Moves a focused ListView exactly one enabled row per Up/Down press.
     * A row already fully on screen stays where it is; a row partly or not on
     * screen is brought in flush with the edge it comes from. Offsets are taken
     * from inside the list padding so they never add up press after press.
     * Returns false at either end (or when the list isn't focused), so the
     * platform can still move focus to the view above or below.
     */
    fun stepList(list: ListView, event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val dir = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN -> 1
            KeyEvent.KEYCODE_DPAD_UP -> -1
            else -> return false
        }
        if (!list.hasFocus()) return false
        val adapter = list.adapter ?: return false
        val count = adapter.count
        if (count == 0) return false
        val current = list.selectedItemPosition
        var target = if (current == AdapterView.INVALID_POSITION) {
            if (dir > 0) list.firstVisiblePosition else list.lastVisiblePosition
        } else current + dir
        while (target in 0 until count && !adapter.isEnabled(target)) target += dir
        if (target !in 0 until count) return false

        val top = list.paddingTop
        val bottom = list.height - list.paddingBottom
        val row = list.getChildAt(target - list.firstVisiblePosition)
        val rowTop = when {
            row == null -> {
                // not laid out yet: enter at the edge we're moving toward,
                // sized like the row we're leaving
                val h = list.selectedView?.height ?: 0
                if (dir > 0) bottom - h else top
            }
            row.top < top -> top
            row.bottom > bottom -> bottom - row.height
            else -> row.top
        }
        list.setSelectionFromTop(target, (rowTop - top).coerceAtLeast(0))
        return true
    }

    /**
     * Two-line framework rows (android.R.layout.simple_list_item_2) paint their
     * own accent pill and readable text when ListView marks them selected, and
     * the list's own selector (drawn underneath) is turned off.
     */
    fun paintRow(row: View) {
        val ctx = row.context
        row.background = ThemeUtils.dialogRowBackground(ctx)
        val colors = ThemeUtils.dialogRowTextColors(ctx)
        row.findViewById<TextView>(android.R.id.text1)?.setTextColor(colors)
        row.findViewById<TextView>(android.R.id.text2)?.setTextColor(colors)
    }

    fun clearSelector(list: ListView) {
        list.selector = ColorDrawable(Color.TRANSPARENT)
    }

    private const val TEXT_STEP_DP = 60

    /**
     * Plain text in a ScrollView (nothing focusable inside): Up/Down move it
     * by a fixed step instead of the platform's half-screen jump. At the top or
     * bottom it returns false, so focus can go on to the dialog's buttons.
     * Use as the ScrollView's OnKeyListener.
     */
    fun stepTextScroll(scroll: ScrollView, event: KeyEvent): Boolean {
        val dir = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN -> 1
            KeyEvent.KEYCODE_DPAD_UP -> -1
            else -> return false
        }
        if (!scroll.canScrollVertically(dir)) return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            val step = (TEXT_STEP_DP * scroll.resources.displayMetrics.density).toInt()
            scroll.scrollBy(0, dir * step) // ScrollView clamps at both ends
        }
        return true
    }
}
