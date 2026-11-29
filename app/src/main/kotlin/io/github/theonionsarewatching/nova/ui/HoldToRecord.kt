package io.github.theonionsarewatching.nova.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.EditText
import android.widget.Toast
import io.github.theonionsarewatching.nova.R
import io.github.theonionsarewatching.nova.util.Prefs
import java.io.File

/**
 * Hold-to-record voice note: while the text field is focused, HOLDING the
 * OK/center D-pad key records and RELEASING stops the recording and attaches
 * it. A short tap does nothing — recording only kicks in after the key is
 * held a moment, so there are no accidental recordings. While a recording is
 * live every other key press ends it and throws the file away. Mirrors the
 * recorder dialog's file naming and the user's voice-format setting.
 */
class HoldToRecord(
    private val activity: Activity,
    /** The field hold-to-record applies to, or null when the center key must
     *  keep its other job (e.g. tap-to-send when the softkey bar is off). */
    private val fieldProvider: () -> EditText?,
    private val onDone: (path: String, mime: String, name: String) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var pendingStart: Runnable? = null
    private var recorder: MediaRecorder? = null
    private var recording = false
    private var outFile: File? = null
    private var mime = "audio/mp4"
    private var fileName = ""
    private var startedAt = 0L
    private var indicator: View? = null
    private var timerText: TextView? = null
    private var dotView: View? = null
    /** The recording hit its time limit and was attached before the key came up. */
    private var swallowCenterUp = false
    private val tick = object : Runnable {
        override fun run() {
            if (!recording) return
            val sec = ((System.currentTimeMillis() - startedAt) / 1000).toInt()
            timerText?.text = fmt(sec) + " / " + fmt(MAX_SECONDS)
            // pulse: the dot blinks once a second
            dotView?.alpha = if (sec % 2 == 0) 1f else 0.25f
            handler.postDelayed(this, 500)
        }
    }

    /** True when this call consumed the event. */
    fun dispatch(event: KeyEvent): Boolean {
        if (swallowCenterUp && event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
            if (event.action == KeyEvent.ACTION_UP) swallowCenterUp = false
            return true
        }
        if (recording) {
            // the hold continuing: keep recording
            if (event.action == KeyEvent.ACTION_DOWN &&
                event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER
            ) return true
            // release: stop and attach
            if (event.action == KeyEvent.ACTION_UP &&
                event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER
            ) {
                stopAndAttach()
                return true
            }
            // any other key mid-recording: end it, discard
            if (event.action == KeyEvent.ACTION_DOWN) discard()
            return true
        }
        val field = fieldProvider() ?: return false
        if (!field.hasFocus()) return false
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.keyCode != KeyEvent.KEYCODE_DPAD_CENTER) return false
                if (event.repeatCount > 0) return true // the hold is in progress
                if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 72)
                    Toast.makeText(activity, R.string.mic_permission_hint, Toast.LENGTH_SHORT).show()
                    return true
                }
                pendingStart = Runnable {
                    // the focus may have moved during the hold
                    if (fieldProvider()?.hasFocus() == true) start()
                }.also { handler.postDelayed(it, HOLD_DELAY_MS) }
                return true
            }
            KeyEvent.ACTION_UP -> {
                pendingStart?.let { handler.removeCallbacks(it) }
                pendingStart = null
                // short tap: fell through the threshold, nothing happens
                return false
            }
            else -> return false
        }
    }

    /** Stop a live recording and drop the file; safe to call anytime. */
    fun cancel() {
        if (recording) discard()
        pendingStart?.let { handler.removeCallbacks(it) }
        pendingStart = null
    }

    private fun start() {
        pendingStart = null
        val fmt = Prefs.get(activity).voiceFormat
        mime = when (fmt) { "amr" -> "audio/amr"; "3gp" -> "audio/3gpp"; else -> "audio/mp4" }
        val ext = when (fmt) { "amr" -> "amr"; "3gp" -> "3gp"; else -> "m4a" }
        val dir = File(activity.filesDir, "parts").apply { mkdirs() }
        val stamp = java.text.SimpleDateFormat("HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val f = File(dir, "Recording_${stamp}_out_${System.currentTimeMillis()}.$ext")
        try {
            @Suppress("DEPRECATION")
            val r = MediaRecorder()
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            when (fmt) {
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
                    r.setAudioSamplingRate(44100)
                    r.setAudioEncodingBitRate(64000)
                }
            }
            r.setOutputFile(f.absolutePath)
            r.setMaxDuration(MAX_SECONDS * 1000)
            r.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                    handler.post {
                        if (recording) {
                            swallowCenterUp = true
                            stopAndAttach()
                        }
                    }
                }
            }
            r.prepare()
            r.start()
            recorder = r
            outFile = f
            fileName = f.name
            recording = true
            startedAt = System.currentTimeMillis()
            showIndicator()
        } catch (_: Exception) {
            runCatching { f.delete() }
            Toast.makeText(activity, R.string.rec_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopAndAttach() {
        hideIndicator()
        val r = recorder
        recorder = null
        recording = false
        val ok = try {
            r?.stop()
            outFile?.exists() == true && (outFile?.length() ?: 0L) > 0L
        } catch (_: Exception) {
            false
        }
        runCatching { r?.release() }
        val f = outFile
        outFile = null
        if (ok && f != null) {
            onDone(f.absolutePath, mime, fileName)
        } else {
            runCatching { f?.delete() }
            Toast.makeText(activity, R.string.hold_rec_too_short, Toast.LENGTH_SHORT).show()
        }
    }

    private fun discard() {
        hideIndicator()
        val r = recorder
        recorder = null
        recording = false
        try { r?.stop() } catch (_: Exception) {}
        runCatching { r?.release() }
        runCatching { outFile?.delete() }
        outFile = null
    }

    /**
     * A banner over the bottom of the screen that stays up for the whole hold:
     * a blinking red dot, a running timer with the limit, and the release hint.
     * Added to the window's content frame, so it never takes focus or keys.
     */
    private fun showIndicator() {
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
            text = fmt(0) + " / " + fmt(MAX_SECONDS)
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
        handler.post(tick)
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
        /** How long OK/center must be held before recording starts. */
        private const val HOLD_DELAY_MS = 350L
        /** Longest hold-to-record note; at the limit it stops and attaches. */
        private const val MAX_SECONDS = 180
    }
}
