package com.shomer.messages.ui

import android.app.Activity
import android.app.AlertDialog
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.LinearLayout
import android.widget.TextView
import com.shomer.messages.R
import java.io.File

/**
 * Records a voice note in-app and hands the finished file to [onDone].
 * Exists because the fleet's recorder apps don't implement the capture
 * contract — opening them can never return a recording. AMR output: tiny
 * files, the classic MMS voice format, playable everywhere.
 */
object AudioRecorderDialog {

    fun show(
        activity: Activity,
        maxBytes: () -> Long = { VoiceRecordingBudget.available(activity) },
        onDone: (path: String, mime: String, name: String) -> Unit
    ) {
        val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
        val stamp = java.text.SimpleDateFormat("MMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
        // format is user-selectable: raw AMR is the one carriers transcode
        val fmt = com.shomer.messages.util.Prefs.get(activity).voiceFormat
        val ext = when (fmt) { "amr" -> "amr"; "3gp" -> "3gp"; else -> "m4a" }
        val mime = when (fmt) {
            "amr" -> "audio/amr"; "3gp" -> "audio/3gpp"; else -> "audio/mp4"
        }
        var outFile: File? = null
        var dialogRef: AlertDialog? = null
        var stopRecordingRef: (() -> Unit)? = null
        var discardInterruptedRef: (() -> Unit)? = null
        var recorder: MediaRecorder? = null
        var recording = false
        var recorded = false
        var attached = false
        var seconds = 0
        var startedAt = 0L
        var budget = 0L
        val handler = Handler(Looper.getMainLooper())
        val audioManager = activity.getSystemService(android.content.Context.AUDIO_SERVICE)
            as android.media.AudioManager
        var focusRequest: Any? = null

        // compact: one fixed status line, narrow Record pill, then
        // tight Cancel / Attach rows in our own column (the stock buttons
        // looked odd and wasted height on 240px). Same order as before.
        val status = Dialogs.statusLine(activity, activity.getString(R.string.rec_ready))
        val toggle = Dialogs.pillButton(activity, activity.getString(R.string.rec_start))
        lateinit var onAttach: () -> Unit
        val cancelRow = Dialogs.compactRow(activity, activity.getString(android.R.string.cancel)) {
            dialogRef?.dismiss()
        }
        val attachRow = Dialogs.compactRow(activity, activity.getString(R.string.attach_recording)) { onAttach() }
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(10), dp(8))
            addView(status)
            addView(toggle)
            addView(cancelRow)
            addView(attachRow)
        }

        lateinit var tick: Runnable
        tick = Runnable {
            if (recording) {
                seconds = ((SystemClock.elapsedRealtime() - startedAt) / 1000).toInt()
                status.text = formatClock(seconds)
                if (recorder?.captureSilenced() == true) {
                    discardInterruptedRef?.invoke()
                } else if (seconds >= MAX_SECONDS ||
                    (outFile?.length() ?: 0L) >= budget - VoiceRecordingBudget.SEAL_RESERVE
                ) {
                    stopRecordingRef?.invoke()
                } else {
                    handler.postDelayed(tick, 200)
                }
            }
        }

        var focusListener: android.media.AudioManager.OnAudioFocusChangeListener? = null
        fun abandonFocus() {
            try {
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    (focusRequest as? android.media.AudioFocusRequest)?.let { audioManager.abandonAudioFocusRequest(it) }
                } else {
                    @Suppress("DEPRECATION")
                    focusListener?.let { audioManager.abandonAudioFocus(it) }
                }
            } catch (_: Exception) {}
            focusRequest = null
            focusListener = null
        }
        fun requestFocus(expected: MediaRecorder) {
            val listener = android.media.AudioManager.OnAudioFocusChangeListener { change ->
                if (change == android.media.AudioManager.AUDIOFOCUS_LOSS ||
                    change == android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    handler.post { if (recorder === expected) discardInterruptedRef?.invoke() }
                }
            }
            focusListener = listener
            try {
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    val req = android.media.AudioFocusRequest.Builder(
                        android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                        .setOnAudioFocusChangeListener(listener, handler)
                        .build()
                    focusRequest = req
                    audioManager.requestAudioFocus(req)
                } else {
                    @Suppress("DEPRECATION") audioManager.requestAudioFocus(listener,
                        android.media.AudioManager.STREAM_VOICE_CALL,
                        android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                }
            } catch (_: Exception) {}
        }

        var screenHeld = false

        fun stopRecording(keep: Boolean) {
            handler.removeCallbacks(tick)
            if (screenHeld) {
                activity.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                screenHeld = false
            }
            if (!recording) return
            recording = false
            seconds = ((SystemClock.elapsedRealtime() - startedAt) / 1000).toInt()
            abandonFocus()
            val r = recorder
            recorder = null
            val silenced = r?.captureSilenced() == true
            val stopped = r != null && runCatching { r.stop() }.isSuccess
            runCatching { r?.release() }
            val file = outFile
            recorded = keep && !silenced && stopped && file != null && file.length() in 1..budget
            if (!recorded) {
                runCatching { file?.delete() }
                outFile = null
            }
            toggle.text = activity.getString(R.string.rec_start)
            status.text = if (recorded) {
                activity.getString(R.string.rec_done_fmt, seconds / 60, seconds % 60)
            } else {
                activity.getString(if (keep) R.string.rec_failed else R.string.rec_ready)
            }
            if (recorded) attachRow.requestFocus()
        }

        fun startRecording() {
            var r: MediaRecorder? = null
            var candidate: File? = null
            val available = runCatching { maxBytes() }.getOrDefault(0)
            if (available < VoiceRecordingBudget.MIN_BYTES) {
                status.text = activity.getString(R.string.voice_note_no_room)
                return
            }
            try {
                val dir = File(activity.filesDir, "parts").apply { mkdirs() }
                val file = File.createTempFile("Voice_${stamp}_", ".$ext", dir)
                candidate = file
                @Suppress("DEPRECATION")
                r = MediaRecorder()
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
                        // voice settings — 16 kHz mono ~24 kbps,
                        // same speech quality, files about 3x smaller than
                        // the old 44 kHz / 64 kbps
                        r.setAudioChannels(1)
                        r.setAudioSamplingRate(16000)
                        r.setAudioEncodingBitRate(24000)
                    }
                }
                val newRecorder = r
                r.setOutputFile(file.absolutePath)
                r.setMaxFileSize(available)
                r.setMaxDuration((MAX_SECONDS + 1) * 1000)
                r.setOnInfoListener { _, what, _ ->
                    if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED ||
                        what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                        handler.post { if (recorder === newRecorder) stopRecording(true) }
                    }
                }
                r.setOnErrorListener { _, _, _ ->
                    handler.post {
                        if (recorder === newRecorder) {
                            stopRecording(false)
                            status.text = activity.getString(R.string.rec_failed)
                        }
                    }
                }
                requestFocus(newRecorder)
                r.prepare()
                r.start()
                runCatching { outFile?.delete() }
                outFile = file
                recorder = r
                budget = available
                recording = true
                recorded = false
                seconds = 0
                startedAt = SystemClock.elapsedRealtime()
                status.text = "0:00"
                toggle.text = activity.getString(R.string.rec_stop)
                handler.postDelayed(tick, 200)
                // keep the screen on while recording — only once the recorder
                // really started, so a failed start never holds the screen
                try {
                    val flag = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                    val window = activity.window
                    if (window != null && (window.attributes.flags and flag) == 0) {
                        window.addFlags(flag)
                        screenHeld = true
                    }
                } catch (_: Exception) {}
            } catch (e: Exception) {
                status.text = activity.getString(R.string.rec_failed)
                // release the NEW recorder (the mic stayed blocked)
                try { r?.release() } catch (_: Exception) {}
                recorder = null
                recording = false
                abandonFocus()
                runCatching { candidate?.delete() }
            }
        }

        stopRecordingRef = { stopRecording(true) }
        discardInterruptedRef = { stopRecording(false) }
        toggle.setOnClickListener { if (recording) stopRecording(true) else startRecording() }

        // An interruption stops the microphone without keeping the incomplete take.
        val lifecycle = object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityPaused(a: Activity) { if (a === activity && recording) stopRecording(false) }
            override fun onActivityCreated(a: Activity, b: android.os.Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: android.os.Bundle) {}
            override fun onActivityDestroyed(a: Activity) {
                if (a === activity) runCatching { dialogRef?.dismiss() }
            }
        }
        val dialog = DsmsFrameworkAlertBuilder(activity)
            .setCustomTitle(Dialogs.title(activity, activity.getString(R.string.attach_menu_record)))
            .setView(column)
            .create()
        dialogRef = dialog
        onAttach = {
            stopRecording(true)
            val file = outFile
            val available = runCatching { maxBytes() }.getOrDefault(0)
            if (!recorded || file == null) {
                status.text = activity.getString(R.string.rec_nothing)
            } else if (file.length() !in 1..available) {
                status.text = activity.getString(R.string.voice_note_no_room)
            } else {
                try {
                    onDone(file.absolutePath, mime, "Voice_${stamp}.$ext")
                    attached = true
                    dialog.dismiss()
                } catch (_: Exception) {
                    status.text = activity.getString(R.string.rec_failed)
                }
            }
        }
        dialog.setOnDismissListener {
            if (recording) stopRecording(false)
            abandonFocus()
            activity.application.unregisterActivityLifecycleCallbacks(lifecycle)
            // Cancel / Back after recording used to keep the file
            if (!attached) runCatching { outFile?.delete() }
            handler.removeCallbacksAndMessages(null)
        }
        dialog.show()
        activity.application.registerActivityLifecycleCallbacks(lifecycle)
        toggle.requestFocus()
    }

    private fun formatClock(seconds: Int) = "%d:%02d".format(seconds / 60, seconds % 60)
    private const val MAX_SECONDS = 180
}
