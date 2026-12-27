package com.shomer.messages.ui

import android.content.DialogInterface
import android.text.InputFilter
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import com.shomer.messages.R
import com.shomer.messages.dpad.Dpad
import com.shomer.messages.util.ChatFilterLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The one pop-up that asks for, sets and changes the whitelist / blacklist password. */
object ChatFilterPassword {

    private enum class Step(val title: Int) {
        CURRENT(R.string.cf_pw_enter), NEW(R.string.cf_pw_new), AGAIN(R.string.cf_pw_again)
    }

    /** Runs [onDone] after the right password, or after a first one was set. */
    fun ask(activity: BaseActivity, onCancel: () -> Unit = {}, onDone: () -> Unit) = show(activity, false, onCancel, onDone)

    /** The present password first, then a new one, typed twice. */
    fun change(activity: BaseActivity, onDone: () -> Unit) = show(activity, true, {}, onDone)

    /** Digits never show, not even the last one for a moment. */
    private object AllDots : PasswordTransformationMethod() {
        override fun getTransformation(source: CharSequence, view: View): CharSequence = object : CharSequence {
            override val length get() = source.length
            override fun get(index: Int) = '•'
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = "•".repeat(endIndex - startIndex)
            override fun toString() = "•".repeat(source.length)
        }
    }

    private fun show(activity: BaseActivity, change: Boolean, onCancel: () -> Unit, onDone: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        val lock = ChatFilterLock.get(activity)
        val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
        var step = if (lock.isSet) Step.CURRENT else Step.NEW
        var letters = lock.letters
        var first = ""
        var busy = false
        var finished = false

        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
        }
        val note = TextView(activity).apply { textSize = 12f }
        val input = EditText(activity).apply {
            setSingleLine(true)
            filters = arrayOf(InputFilter.LengthFilter(ChatFilterLock.MAX_LENGTH))
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSaveEnabled = false
            if (android.os.Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        // Low enough for the note, the box and this row to fit the small screen together.
        input.setPadding(input.paddingLeft, dp(3), input.paddingRight, dp(8))
        input.minimumHeight = 0
        input.minHeight = 0
        val keys = Dialogs.compactRow(activity, "") {}.apply { minHeight = dp(28) }
        column.addView(note)
        column.addView(input)
        column.addView(keys)

        fun useKeys() {
            input.setText("")
            input.inputType = if (letters) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                else InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            // With letters the last one shows for a moment (Android's own way): one key holds several.
            input.transformationMethod = if (letters) PasswordTransformationMethod.getInstance() else AllDots
            keys.setText(if (letters) R.string.cf_pw_digits else R.string.cf_pw_letters)
        }
        useKeys()

        val dialog = DsmsAlertBuilder(activity)
            .setTitle(step.title)
            .setView(android.widget.ScrollView(activity).apply { addView(column) })
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel) { d, _ -> d.cancel() }
            .create()

        fun explain(problem: String? = null) {
            note.text = problem ?: when (step) {
                Step.CURRENT -> ""
                Step.NEW -> activity.getString(if (change) R.string.cf_pw_min else R.string.cf_pw_first, ChatFilterLock.MIN_LENGTH)
                Step.AGAIN -> activity.getString(R.string.cf_pw_again_sub)
            }
            note.visibility = if (note.text.isEmpty()) View.GONE else View.VISIBLE
        }

        fun go(next: Step, problem: String? = null) {
            step = next
            dialog.setTitle(next.title)
            input.setText("")
            // Between typing it and repeating it the kind of keys stays the same.
            keys.visibility = if (next == Step.AGAIN) View.GONE else View.VISIBLE
            explain(problem)
            input.requestFocus()
        }

        fun waiting(ms: Long): String {
            val s = (ms + 999) / 1000
            return activity.getString(R.string.cf_pw_wait, "%d:%02d".format(s / 60, s % 60))
        }

        fun done() {
            finished = true
            dialog.dismiss()
            onDone()
        }

        fun submit() {
            if (busy || finished) return
            val typed = input.text.toString()
            when (step) {
                Step.CURRENT -> {
                    if (typed.isEmpty() || lock.waitLeft() > 0) return
                    busy = true
                    explain(activity.getString(R.string.cf_pw_checking))
                    activity.lifecycleScope.launch {
                        val answer = withContext(Dispatchers.Default) { lock.check(typed) }
                        busy = false
                        if (finished) return@launch
                        when (answer) {
                            ChatFilterLock.Answer.RIGHT -> if (change) go(Step.NEW) else done()
                            ChatFilterLock.Answer.NOT_SAVED -> go(Step.CURRENT, activity.getString(R.string.cf_pw_not_saved))
                            else -> go(Step.CURRENT, activity.getString(R.string.cf_pw_wrong))
                        }
                    }
                }
                Step.NEW -> {
                    if (typed.length < ChatFilterLock.MIN_LENGTH) {
                        explain(activity.getString(R.string.cf_pw_short, ChatFilterLock.MIN_LENGTH))
                    } else {
                        first = typed
                        go(Step.AGAIN)
                    }
                }
                Step.AGAIN -> {
                    if (typed != first) {
                        first = ""
                        go(Step.NEW, activity.getString(R.string.cf_pw_mismatch))
                        return
                    }
                    busy = true
                    explain(activity.getString(R.string.cf_pw_saving))
                    activity.lifecycleScope.launch {
                        val saved = withContext(Dispatchers.Default) { lock.set(typed, letters) }
                        busy = false
                        if (finished) return@launch
                        if (saved) done() else go(Step.NEW, activity.getString(R.string.cf_pw_not_saved))
                    }
                }
            }
        }

        keys.setOnClickListener {
            if (busy) return@setOnClickListener
            letters = !letters
            useKeys()
            input.requestFocus()
        }
        // OK in the field, from the keyboard or straight from the key.
        input.setOnEditorActionListener { _, _, event ->
            if (event == null) submit()
            true
        }
        var okDown = false
        input.setOnKeyListener { _, code, event ->
            if (!Dpad.isOk(code)) return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_DOWN) { if (event.repeatCount == 0) okDown = true }
            else if (okDown) { okDown = false; if (!event.isCanceled) submit() }
            true
        }
        // Leaving the screen, or the screen going off, drops the pop-up and what was typed.
        val watcher = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) dialog.dismiss() }
        dialog.setOnCancelListener { finished = true; onCancel() }
        dialog.setOnDismissListener {
            finished = true
            first = ""
            activity.lifecycle.removeObserver(watcher)
        }
        explain()
        activity.lifecycle.addObserver(watcher)
        dialog.show()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener { submit() }
        input.requestFocus()
        activity.lifecycleScope.launch {
            var shown = false
            while (isActive && !finished) {
                val left = if (step == Step.CURRENT && !busy) lock.waitLeft() else 0
                if (left > 0) { waiting(left).let { if (note.text.toString() != it) note.text = it }; note.visibility = View.VISIBLE; shown = true }
                else if (shown) { shown = false; explain() }
                delay(500)
            }
        }
    }
}
