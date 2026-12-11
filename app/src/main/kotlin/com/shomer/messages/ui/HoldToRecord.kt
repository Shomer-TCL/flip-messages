package com.shomer.messages.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.EditText
import android.widget.Toast
import com.shomer.messages.R
import com.shomer.messages.util.Prefs
import java.io.File

/**
 * One physical hold records a voice note. Only that uncanceled release
 * attaches it; a fresh short tap still works for the optional Send shortcut.
 */
class HoldToRecord(
    private val activity: Activity,
    private val fieldProvider: () -> EditText?,
    private val onDone: (path: String, mime: String, name: String) -> Unit,
    private val onTap: () -> Unit = {},
    private val maxBytes: () -> Long = { VoiceRecordingBudget.available(activity) }
) {
    private data class Clip(val file: File, val mime: String, val name: String, val budget: Long)
    private data class Capture(val recorder: MediaRecorder, val clip: Clip, val startedAt: Long)

    private val handler = Handler(Looper.getMainLooper())
    private val press = VoicePress()
    private var field: EditText? = null
    private var pendingStart: Runnable? = null
    private var capture: Capture? = null
    private var sealedClip: Clip? = null
    private var canceledBack: VoicePress.Key? = null
    private var indicator: View? = null
    private var timerText: TextView? = null
    private var dotView: View? = null
    private val tick = object : Runnable {
        override fun run() {
            val live = capture ?: return
            if (!fieldStillOwnsGesture() || live.recorder.captureSilenced()) {
                cancel()
                return
            }
            val elapsed = SystemClock.elapsedRealtime() - live.startedAt
            if (elapsed >= MAX_DURATION_MS ||
                live.clip.file.length() >= live.clip.budget - VoiceRecordingBudget.SEAL_RESERVE
            ) {
                // Stop immediately at the limit, but never attach without release.
                seal()
                return
            }
            val sec = (elapsed / 1000).toInt()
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

    /** True only for keys owned by the composer or the gesture being canceled. */
    fun dispatch(event: KeyEvent): Boolean {
        val key = event.pressKey()
        if (event.keyCode != KeyEvent.KEYCODE_DPAD_CENTER) {
            if (canceledBack == key) {
                if (event.action == KeyEvent.ACTION_UP) canceledBack = null
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN && press.active) {
                cancel()
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    canceledBack = key
                    return true
                }
            }
            return false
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
                field = null
                when (release) {
                    VoicePress.Release.TAP -> { discard(); onTap() }
                    VoicePress.Release.ATTACH -> attach()
                    else -> discard()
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
        val ext = when (format) { "amr" -> "amr"; "3gp" -> "3gp"; else -> "m4a" }
        val mime = when (format) { "amr" -> "audio/amr"; "3gp" -> "audio/3gpp"; else -> "audio/mp4" }
        val stamp = java.text.SimpleDateFormat("MMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
        var outFile: File? = null
        var pending: MediaRecorder? = null
        try {
            val directory = File(activity.filesDir, "parts").apply { mkdirs() }
            val file = File.createTempFile("Voice_${stamp}_", ".$ext", directory)
            outFile = file
            @Suppress("DEPRECATION") val r = MediaRecorder()
            pending = r
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            when (format) {
                "amr" -> {
                    r.setOutputFormat(MediaRecorder.OutputFormat.AMR_NB)
                    r.setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB)
                }
                "3gp" -> {
                    r.setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP)
                    r.setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB)
                }
                else -> {
                    r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    r.setAudioChannels(1)
                    r.setAudioSamplingRate(16000)
                    r.setAudioEncodingBitRate(24000)
                }
            }
            r.setOutputFile(file.absolutePath)
            // Native limits are backstops; the regular tick stops a little
            // early so there is space to finalize the media container.
            r.setMaxDuration((MAX_DURATION_MS + 1000).toInt())
            r.setMaxFileSize(budget)
            r.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED ||
                    what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED
                ) handler.post { if (capture?.recorder === r) seal() }
            }
            r.setOnErrorListener { _, _, _ -> handler.post {
                if (capture?.recorder === r) {
                    cancel()
                    DsmsToast.makeText(activity, R.string.rec_failed, Toast.LENGTH_SHORT).show()
                }
            } }
            r.prepare()
            r.start()
            capture = Capture(r, Clip(file, mime, "Voice_${stamp}.$ext", budget), SystemClock.elapsedRealtime())
            pending = null
            if (!fieldStillOwnsGesture()) { cancel(); return }
            field?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            showIndicator()
        } catch (_: Exception) {
            runCatching { pending?.release() }
            discard()
            runCatching { outFile?.delete() }
            DsmsToast.makeText(activity, R.string.rec_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun finishCapture(): Clip? {
        hideIndicator()
        val live = capture ?: return null
        capture = null
        val silenced = live.recorder.captureSilenced()
        val stopped = runCatching { live.recorder.stop() }.isSuccess
        runCatching { live.recorder.release() }
        val clip = live.clip
        if (!silenced && stopped && clip.file.length() in 1..clip.budget) return clip
        runCatching { clip.file.delete() }
        return null
    }

    private fun seal() {
        val live = capture ?: return
        val seconds = ((SystemClock.elapsedRealtime() - live.startedAt) / 1000).toInt()
        sealedClip = finishCapture()
        if (sealedClip != null) {
            showIndicator(seconds, running = false)
        } else {
            DsmsToast.makeText(activity, R.string.rec_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun attach() {
        val hadCapture = capture != null
        val clip = sealedClip ?: finishCapture()
        hideIndicator()
        sealedClip = null
        if (clip == null) {
            if (hadCapture) DsmsToast.makeText(activity, R.string.hold_rec_too_short, Toast.LENGTH_SHORT).show()
            return
        }
        val limit = runCatching { maxBytes() }.getOrDefault(0)
        if (clip.file.length() !in 1..limit) {
            runCatching { clip.file.delete() }
            DsmsToast.makeText(activity, R.string.voice_note_no_room, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            onDone(clip.file.absolutePath, clip.mime, clip.name)
        } catch (_: Exception) {
            runCatching { clip.file.delete() }
            DsmsToast.makeText(activity, R.string.rec_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun discard() {
        finishCapture()?.file?.let { runCatching { it.delete() } }
        sealedClip?.file?.let { runCatching { it.delete() } }
        sealedClip = null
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

    companion object {
        private const val MAX_DURATION_MS = 180_000L
    }
}
