package com.shomer.messages.ui

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.LinearLayout
import com.shomer.messages.R
import com.shomer.messages.util.Prefs

/** Records an MMS-sized voice note in-app rather than opening an external recorder. */
object AudioRecorderDialog {

    fun show(
        activity: Activity,
        maxBytes: () -> Long = { VoiceRecordingBudget.available(activity) },
        onDone: (path: String, mime: String, name: String) -> Unit
    ) {
        val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
        val handler = Handler(Looper.getMainLooper())
        var capture: VoiceCapture? = null
        var recorded: VoiceCapture.Clip? = null
        var startedAt: Long? = null
        var attachAfterStop = false
        var stopping = false
        var closed = false
        var screenHeld = false

        val status = Dialogs.statusLine(activity, activity.getString(R.string.rec_ready))
        val toggle = Dialogs.pillButton(activity, activity.getString(R.string.rec_start))
        lateinit var onAttach: () -> Unit
        lateinit var onCancel: () -> Unit
        val cancelRow = Dialogs.compactRow(activity, activity.getString(android.R.string.cancel)) { onCancel() }
        val attachRow = Dialogs.compactRow(activity, activity.getString(R.string.attach_recording)) { onAttach() }
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(10), dp(8))
            addView(status)
            addView(toggle)
            addView(cancelRow)
            addView(attachRow)
        }
        val dialog = DsmsFrameworkAlertBuilder(activity)
            .setCustomTitle(Dialogs.title(activity, activity.getString(R.string.attach_menu_record)))
            .setView(column)
            .create()

        val tick = object : Runnable {
            override fun run() {
                val start = startedAt ?: return
                status.text = formatClock(((SystemClock.elapsedRealtime() - start) / 1000).toInt())
                handler.postDelayed(this, 200)
            }
        }
        fun clearBusy() {
            handler.removeCallbacks(tick)
            if (screenHeld) {
                activity.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                screenHeld = false
            }
            startedAt = null
            stopping = false
            attachAfterStop = false
            toggle.text = activity.getString(R.string.rec_start)
        }
        fun discardActive() {
            val take = capture ?: return
            capture = null
            take.discard()
            clearBusy()
            status.setText(R.string.rec_ready)
        }

        fun attach() {
            val clip = recorded
            if (clip == null) {
                status.setText(R.string.rec_nothing)
                return
            }
            val available = runCatching { maxBytes() }.getOrDefault(0)
            if (clip.bytes !in 1..available) {
                status.setText(R.string.voice_note_no_room)
                return
            }
            try {
                onDone(clip.file.absolutePath, clip.mime, clip.name)
                recorded = null
                dialog.dismiss()
            } catch (_: Exception) {
                status.setText(R.string.rec_failed)
            }
        }

        fun finishTake(take: VoiceCapture, clip: VoiceCapture.Clip?, seconds: Int, failure: VoiceCapture.Failure?) {
            if (closed || capture !== take) {
                VoiceCapture.delete(clip)
                return
            }
            capture = null
            val shouldAttach = attachAfterStop
            clearBusy()
            if (clip == null) {
                status.setText(if (failure == VoiceCapture.Failure.INTERRUPTED) R.string.rec_ready else R.string.rec_failed)
                return
            }
            VoiceCapture.delete(recorded)
            recorded = clip
            status.text = activity.getString(R.string.rec_done_fmt, seconds / 60, seconds % 60)
            attachRow.requestFocus()
            if (shouldAttach) attach()
        }

        fun startRecording() {
            val budget = runCatching { maxBytes() }.getOrDefault(0)
            if (budget < VoiceRecordingBudget.MIN_BYTES) {
                status.setText(R.string.voice_note_no_room)
                return
            }
            val take = VoiceCapture(activity, Prefs.get(activity).voiceFormat, budget,
                onStarted = started@{ owner, at ->
                    if (closed || capture !== owner || stopping) return@started
                    if (!column.hasWindowFocus()) { discardActive(); return@started }
                    VoiceCapture.delete(recorded)
                    recorded = null
                    startedAt = at
                    handler.post(tick)
                    val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                    activity.window?.let { window ->
                        if (window.attributes.flags and flag == 0) {
                            window.addFlags(flag)
                            screenHeld = true
                        }
                    }
                },
                onFinished = ::finishTake
            )
            capture = take
            toggle.text = activity.getString(R.string.rec_stop)
            take.start()
        }

        fun stopForReview() {
            stopping = true
            handler.removeCallbacks(tick)
            capture?.seal()
        }

        toggle.setOnClickListener {
            if (capture == null) startRecording()
            else if (!stopping) {
                if (startedAt == null) discardActive() else stopForReview()
            }
        }
        onAttach = {
            if (capture == null) {
                attach()
            } else if (startedAt == null) {
                discardActive()
                status.setText(R.string.rec_nothing)
            } else {
                attachAfterStop = true
                if (!stopping) stopForReview()
            }
        }
        onCancel = {
            discardActive()
            dialog.dismiss()
        }
        dialog.setOnCancelListener { discardActive() }
        val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (!focused) discardActive()
        }
        val lifecycle = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPaused(a: Activity) { if (a === activity) discardActive() }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {
                if (a === activity) {
                    discardActive()
                    dialog.dismiss()
                }
            }
        }
        dialog.setOnDismissListener {
            closed = true
            discardActive()
            activity.application.unregisterActivityLifecycleCallbacks(lifecycle)
            column.viewTreeObserver.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focus)
            VoiceCapture.delete(recorded)
            recorded = null
        }
        dialog.show()
        column.viewTreeObserver.addOnWindowFocusChangeListener(focus)
        activity.application.registerActivityLifecycleCallbacks(lifecycle)
        toggle.requestFocus()
    }

    private fun formatClock(seconds: Int) = "%d:%02d".format(seconds / 60, seconds % 60)
}
