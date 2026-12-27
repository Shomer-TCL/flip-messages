package com.shomer.messages.ui

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/** A single take. All recorder, audio-focus and staging-file operations belong to one worker. */
internal class VoiceCapture(
    context: Context,
    private val format: String,
    private val budget: Long,
    private val onStarted: (VoiceCapture, Long) -> Unit,
    private val onFinished: (VoiceCapture, Clip?, Int, Failure?) -> Unit
) {
    data class Clip(val file: File, val mime: String, val name: String, val bytes: Long)
    enum class Failure { START, SHORT, INTERRUPTED }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val intent = VoiceCaptureIntent()

    // Worker-confined state. In particular, a cancellation never calls release concurrently
    // with a native prepare/start. It takes effect at the next safe boundary.
    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var startedAt: Long? = null
    private var done = false
    private var check: ScheduledFuture<*>? = null
    private var abandonFocus: (() -> Unit)? = null
    private val suffix = when (format) { "amr" -> "amr"; "3gp" -> "3gp"; else -> "m4a" }
    private val mime = when (format) { "amr" -> "audio/amr"; "3gp" -> "audio/3gpp"; else -> "audio/mp4" }
    private val stamp = SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date())

    fun start() {
        takes.incrementAndGet()
        worker.execute { open() }
    }

    fun seal() {
        intent.requestSeal()
        worker.execute { finish(true) }
    }

    fun discard() {
        intent.discard()
        worker.execute { finish(false) }
    }

    private fun open() {
        if (!intent.mayOpen()) { finish(false, Failure.SHORT); return }
        try {
            if (!acquireFocus()) { finish(false, Failure.INTERRUPTED); return }
            if (!intent.mayOpen()) { finish(false, Failure.SHORT); return }
            val candidate = File.createTempFile("Voice_${stamp}_", ".$suffix", File(app.filesDir, "parts").apply { mkdirs() })
            file = candidate
            @Suppress("DEPRECATION") val r = MediaRecorder()
            recorder = r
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
            r.setOutputFile(candidate.absolutePath)
            r.setMaxDuration((MAX_DURATION_MS + 1000).toInt())
            r.setMaxFileSize(budget)
            r.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED ||
                    what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED
                ) worker.execute { finish(true) }
            }
            r.setOnErrorListener { _, _, _ -> interrupt() }
            if (!intent.mayOpen()) { finish(false, Failure.SHORT); return }
            r.prepare()
            if (!intent.mayOpen()) { finish(false, Failure.SHORT); return }
            r.start()
            val now = SystemClock.elapsedRealtime()
            startedAt = now
            if (!intent.didStart()) { finish(false, Failure.SHORT); return }
            main.post { onStarted(this, now) }
            check = worker.scheduleWithFixedDelay({
                when {
                    intent.discarded() || intent.interrupted() || r.captureSilenced() -> finish(false, Failure.INTERRUPTED)
                    SystemClock.elapsedRealtime() - now >= MAX_DURATION_MS ||
                        candidate.length() >= budget - VoiceRecordingBudget.SEAL_RESERVE -> finish(true)
                    else -> Unit
                }
            }, 200, 200, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            finish(false, Failure.START)
        }
    }

    private fun acquireFocus(): Boolean {
        val audio = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val listener = AudioManager.OnAudioFocusChangeListener { change ->
            if (change < 0) interrupt()
        }
        val result = if (Build.VERSION.SDK_INT >= 26) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setOnAudioFocusChangeListener(listener, main).build()
            abandonFocus = { audio.abandonAudioFocusRequest(request) }
            audio.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            abandonFocus = { audio.abandonAudioFocus(listener) }
            @Suppress("DEPRECATION")
            audio.requestAudioFocus(listener, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        }
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun interrupt() {
        if (intent.interrupt()) worker.execute { finish(false, Failure.INTERRUPTED) }
    }

    private fun finish(keep: Boolean, failure: Failure? = null) {
        if (done) return
        done = true
        check?.cancel(false)
        val r = recorder
        recorder = null
        val start = startedAt
        val silenced = r?.captureSilenced() == true
        val stopped = r != null && start != null && runCatching { r.stop() }.isSuccess
        runCatching { r?.release() }
        val completion = intent.finish()
        val canKeep = completion == VoiceCaptureIntent.Completion.KEEP && keep
        runCatching { abandonFocus?.invoke() }
        abandonFocus = null
        val candidate = file
        file = null
        val bytes = candidate?.length() ?: 0L
        val clip = if (canKeep && !silenced && stopped && candidate != null && bytes in 1..budget) {
            Clip(candidate, mime, "Voice_${stamp}.$suffix", bytes)
        } else {
            runCatching { candidate?.delete() }
            null
        }
        val seconds = if (start == null) 0 else ((SystemClock.elapsedRealtime() - start) / 1000).toInt()
        main.post {
            if (!intent.discarded()) onFinished(this, clip, seconds,
                if (clip != null) null else if (completion == VoiceCaptureIntent.Completion.INTERRUPTED || silenced) Failure.INTERRUPTED else failure ?: Failure.SHORT)
            else delete(clip)
            takes.decrementAndGet()
        }
    }

    companion object {
        private val takes = java.util.concurrent.atomic.AtomicInteger()
        /** From the start of a take until its clip was handed over. */
        val live: Boolean get() = takes.get() > 0

        private const val MAX_DURATION_MS = 180_000L
        // Serial across both entry points, so the microphone cannot be opened by a new
        // take while a canceled take is still unwinding its native startup or cleanup.
        private val worker = ScheduledThreadPoolExecutor(1, ThreadFactory { Thread(it, "voice-capture") }).apply {
            removeOnCancelPolicy = true
        }

        fun delete(clip: Clip?) {
            if (clip != null) worker.execute { runCatching { clip.file.delete() } }
        }
    }
}
