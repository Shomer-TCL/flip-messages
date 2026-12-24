package com.shomer.messages.ui

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.EditText
import android.widget.Toast
import com.shomer.messages.R
import com.shomer.messages.util.Prefs

/**
 * One physical hold records a voice note. Only that uncanceled release
 * attaches it. A short press is an ordinary OK: it is held back until the key
 * comes up (the keyboard acts on key-down, before anyone can know whether it
 * is a hold) and is then given to the keyboard as a fresh press. What the
 * keyboard doesn't take is a new line.
 */
class HoldToRecord(
    private val activity: Activity,
    private val fieldProvider: () -> EditText?,
    private val onDone: (path: String, mime: String, name: String) -> Unit,
    private val maxBytes: () -> Long = { VoiceRecordingBudget.available(activity) }
) {
    private val handler = Handler(Looper.getMainLooper())
    private val press = VoicePress()
    private var field: EditText? = null
    private var pendingStart: Runnable? = null
    private var capture: VoiceCapture? = null
    private var startedAt: Long? = null
    private var sealedClip: VoiceCapture.Clip? = null
    private var released = false
    private var canceledBack: VoicePress.Key? = null
    private val replays = ReplayedPresses()
    private var indicator: View? = null
    private var timerText: TextView? = null
    private var dotView: View? = null
    private val tick = object : Runnable {
        override fun run() {
            val start = startedAt ?: return
            if (!fieldStillOwnsGesture()) {
                cancel()
                return
            }
            val sec = ((SystemClock.elapsedRealtime() - start) / 1000).toInt()
            timerText?.text = fmt(sec)
            dotView?.alpha = if (sec % 2 == 0) 1f else 0.25f
            handler.postDelayed(this, 200)
        }
    }

    private fun KeyEvent.pressKey() = VoicePress.Key(deviceId, keyCode, downTime)

    private fun focusedField() = fieldProvider()?.takeIf {
        !activity.isFinishing && !activity.isDestroyed && activity.hasWindowFocus() && it.hasFocus()
    }

    private fun fieldStillOwnsGesture() = field != null && focusedField() === field

    /**
     * OK in the message box, before the keyboard sees it. The keyboard acts on
     * key-down (word or new line), which killed the hold. True means the caller
     * must route the event to its own key dispatch (which calls [dispatch]) and
     * keep it from the keyboard. A short press comes by here a second time, as
     * [giveToKeyboard]'s own event, and that one goes on to the keyboard.
     */
    fun claimPreIme(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_DPAD_CENTER) return false
        if (replays.owns(event.deviceId, event.downTime)) {
            replays.reached(event.downTime)
            return false
        }
        val key = event.pressKey()
        return press.matches(key) || press.isSuppressed(key) || focusedField() != null
    }

    /**
     * The short press, given to the keyboard as a new OK press through Android's
     * own key path. If the keyboard has a word it takes the key; if it doesn't
     * want the key, the key arrives in [dispatch] and becomes a new line.
     */
    private fun giveToKeyboard() {
        val at = SystemClock.uptimeMillis()
        replays.add(at)
        REPLAYER.execute {
            try {
                val keys = Instrumentation()
                keys.sendKeySync(KeyEvent(at, at, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0))
                keys.sendKeySync(KeyEvent(at, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP,
                    KeyEvent.KEYCODE_DPAD_CENTER, 0))
            } catch (e: Exception) {
                android.util.Log.w("HoldToRecord", "OK could not be passed on: ${e.javaClass.simpleName}")
            }
            // Android didn't bring the press back to the box: do the plain thing here
            handler.post { if (!replays.wasReached(at)) plainOk() }
        }
    }

    /** OK that no keyboard took: ends the word being typed, else a new line. */
    private fun plainOk() {
        val f = focusedField() ?: return
        if (acceptComposingWord(f)) return
        val text = f.text ?: return
        val start = f.selectionStart.coerceAtLeast(0)
        val end = f.selectionEnd.coerceAtLeast(0)
        text.replace(minOf(start, end), maxOf(start, end), "\n")
    }

    private fun acceptComposingWord(f: EditText): Boolean {
        val text = f.text ?: return false
        if (BaseInputConnection.getComposingSpanStart(text) < 0) return false
        BaseInputConnection.removeComposingSpans(text)
        try {
            (activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager).restartInput(f)
        } catch (_: Exception) {}
        return true
    }

    /** True only for keys owned by the composer or the gesture being canceled. */
    fun dispatch(event: KeyEvent): Boolean {
        val key = event.pressKey()
        if (event.keyCode != KeyEvent.KEYCODE_DPAD_CENTER) {
            if (canceledBack == key) {
                if (event.action == KeyEvent.ACTION_UP) canceledBack = null
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN && (press.active || released)) {
                cancel()
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    canceledBack = key
                    return true
                }
            }
            return false
        }

        if (replays.owns(event.deviceId, event.downTime)) {
            replays.reached(event.downTime)
            if (event.action == KeyEvent.ACTION_DOWN) plainOk()
            return true
        }

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (press.matches(key) || press.isSuppressed(key)) return true
                val focused = focusedField() ?: return false
                if (event.repeatCount != 0 || event.isCanceled || event.eventTime < event.downTime) return true
                cancel()
                field = focused
                press.arm(key)
                pendingStart = Runnable {
                    pendingStart = null
                    if (!fieldStillOwnsGesture()) {
                        cancel()
                    } else if (press.beginHold(key)) {
                        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                            != PackageManager.PERMISSION_GRANTED
                        ) {
                            cancel()
                            activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 72)
                        } else {
                            start()
                        }
                    }
                }.also { handler.postAtTime(it, event.downTime + VoicePress.HOLD_DELAY_MS) }
                return true
            }
            KeyEvent.ACTION_UP -> {
                val owned = press.matches(key)
                val release = press.release(key, event.eventTime,
                    fieldStillOwnsGesture() && !event.isCanceled && event.repeatCount == 0)
                if (!owned) return release == VoicePress.Release.CONSUME || focusedField() != null
                clearPendingStart()
                when (release) {
                    VoicePress.Release.TAP -> {
                        cancel()
                        giveToKeyboard()
                    }
                    VoicePress.Release.ATTACH -> releaseCapture()
                    else -> cancel()
                }
                return true
            }
            else -> return false
        }
    }

    /** Stop capture and discard anything not explicitly attached. */
    fun cancel() {
        press.cancel()
        field = null
        clearPendingStart()
        discard()
    }

    private fun clearPendingStart() {
        pendingStart?.let { handler.removeCallbacks(it) }
        pendingStart = null
    }

    private fun start() {
        val budget = runCatching { maxBytes() }.getOrDefault(0)
        if (budget < VoiceRecordingBudget.MIN_BYTES) {
            DsmsToast.makeText(activity, R.string.voice_note_no_room, Toast.LENGTH_SHORT).show()
            return
        }
        val format = Prefs.get(activity).voiceFormat
        val take = VoiceCapture(activity, format, budget, ::started, ::finished)
        capture = take
        take.start()
    }

    private fun started(take: VoiceCapture, at: Long) {
        if (capture !== take || released) return
        if (!fieldStillOwnsGesture()) { cancel(); return }
        startedAt = at
        field?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        showIndicator()
    }

    private fun finished(take: VoiceCapture, clip: VoiceCapture.Clip?, seconds: Int, failure: VoiceCapture.Failure?) {
        if (capture !== take) { VoiceCapture.delete(clip); return }
        capture = null
        startedAt = null
        hideIndicator()
        if (!fieldStillOwnsGesture()) { VoiceCapture.delete(clip); cancel(); return }
        if (clip == null) {
            val wasReleased = released
            cancel()
            if (failure != VoiceCapture.Failure.SHORT || wasReleased) {
                val res = if (failure == VoiceCapture.Failure.SHORT) R.string.hold_rec_too_short else R.string.rec_failed
                DsmsToast.makeText(activity, res, Toast.LENGTH_SHORT).show()
            }
        } else if (released) {
            attach(clip)
        } else {
            sealedClip = clip
            showIndicator(seconds, running = false)
        }
    }

    private fun releaseCapture() {
        released = true
        hideIndicator()
        val clip = sealedClip
        sealedClip = null
        if (clip != null) attach(clip) else capture?.seal() ?: cancel()
    }

    private fun attach(clip: VoiceCapture.Clip) {
        cancel()
        val limit = runCatching { maxBytes() }.getOrDefault(0)
        if (clip.bytes !in 1..limit) {
            VoiceCapture.delete(clip)
            DsmsToast.makeText(activity, R.string.voice_note_no_room, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            onDone(clip.file.absolutePath, clip.mime, clip.name)
        } catch (_: Exception) {
            VoiceCapture.delete(clip)
            DsmsToast.makeText(activity, R.string.rec_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun discard() {
        hideIndicator()
        capture?.discard()
        capture = null
        startedAt = null
        VoiceCapture.delete(sealedClip)
        sealedClip = null
        released = false
    }

    /**
     * A banner over the bottom of the screen that stays up for the whole hold:
     * a blinking red dot, an elapsed timer, and the release action.
     * Added to the window's content frame, so it never takes focus or keys.
     */
    private fun showIndicator(seconds: Int = 0, running: Boolean = true) {
        hideIndicator()
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val d = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val dot = View(activity).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0xFFE53935.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(px(14), px(14)).apply { marginEnd = px(8) }
        }
        val timer = TextView(activity).apply {
            text = fmt(seconds)
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 20f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        val top = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(dot)
            addView(timer)
        }
        val hint = TextView(activity).apply {
            setText(R.string.hold_rec_hint)
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(px(10), px(8), px(10), px(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = px(8).toFloat()
                setColor(0xE6202020.toInt())
            }
            isFocusable = false
            isClickable = false
            elevation = px(8).toFloat()
            addView(top)
            addView(hint)
        }
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ).apply { setMargins(px(12), 0, px(12), 0) }
        root.addView(box, lp)
        indicator = box
        timerText = timer
        dotView = dot
        handler.removeCallbacks(tick)
        if (running) handler.post(tick)
    }

    private fun hideIndicator() {
        handler.removeCallbacks(tick)
        indicator?.let { v -> (v.parent as? ViewGroup)?.removeView(v) }
        indicator = null
        timerText = null
        dotView = null
    }

    private fun fmt(sec: Int) = "%d:%02d".format(sec / 60, sec % 60)

    private companion object {
        /** One at a time, so that quick presses keep their order. Android forbids this on the main thread. */
        val REPLAYER: java.util.concurrent.ExecutorService =
            java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "ok-replay").apply { isDaemon = true } }
    }
}
