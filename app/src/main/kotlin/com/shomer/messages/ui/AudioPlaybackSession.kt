package com.shomer.messages.ui

import android.media.MediaPlayer
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.io.File
import java.io.FileInputStream

/** MediaPlayer, its callbacks, and all native calls belong to one looper, never the keypad thread. */
internal class AudioPlaybackSession(
    private val path: String,
    private val report: (Snapshot) -> Unit,
    private val finished: (failed: Boolean) -> Unit
) {
    data class Snapshot(val position: Int = 0, val duration: Int = 0,
                        val preparing: Boolean = true, val playing: Boolean = false)

    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("voice-attachment").apply { start() }
    private val worker = Handler(thread.looper)
    private val generation = AudioGeneration()
    private var player: MediaPlayer? = null // worker only
    private var ready = false
    private var wanted = false
    private var position = AudioSeekQueue()
    private var clock: Runnable? = null
    private var timeout: Runnable? = null
    private var seekTimeout: Runnable? = null

    /** Keep the old position on a route change; drop all callbacks from the old decoder. */
    fun open(ear: Boolean, oldOutputStopped: (() -> Unit)? = null) {
        val token = generation.next() ?: return
        worker.post {
            if (!generation.owns(token)) return@post
            val last = currentPosition()
            release()
            wanted = false
            if (oldOutputStopped != null) main.post {
                if (generation.owns(token)) oldOutputStopped()
            }
            position = AudioSeekQueue(last)
            post(token, Snapshot(position = last))
            try {
                val mp = MediaPlayer()
                player = mp // own it before even the first possible failure
                mp.setAudioAttributes(audioAttributes(ear))
                mp.setOnPreparedListener { exact ->
                    if (!owns(token, exact)) return@setOnPreparedListener
                    guarded(token) {
                        timeout?.let(worker::removeCallbacks)
                        timeout = null
                        ready = true
                        position.prepared(exact.duration)?.let { seekTo(exact, token, it) }
                        syncPlaying(exact, token)
                    }
                }
                mp.setOnErrorListener { exact, _, _ ->
                    if (owns(token, exact)) fail(token)
                    true
                }
                mp.setOnCompletionListener { exact ->
                    if (!owns(token, exact)) return@setOnCompletionListener
                    guarded(token) {
                        wanted = false
                        position.rewind(exact.duration)?.let { seekTo(exact, token, it) }
                        syncPlaying(exact, token)
                        main.post { if (generation.owns(token)) finished(false) }
                    }
                }
                mp.setOnSeekCompleteListener { exact ->
                    if (owns(token, exact)) guarded(token) {
                        seekTimeout?.let(worker::removeCallbacks)
                        seekTimeout = null
                        val next = position.settled(exact.duration)
                        if (next != null) seekTo(exact, token, next)
                        else publish(exact, token)
                    }
                }
                // Open and set the source off the main thread too. A descriptor lets
                // Qualcomm sniff legacy QCELP containers independently of extension.
                FileInputStream(File(path)).use { mp.setDataSource(it.fd) }
                if (!owns(token, mp)) {
                    release()
                    return@post
                }
                mp.prepareAsync()
                timeout = Runnable { if (owns(token, mp) && !ready) fail(token) }
                    .also { worker.postDelayed(it, 20_000) }
            } catch (_: Exception) {
                if (generation.owns(token)) fail(token) else release()
            }
        }
    }

    fun play(value: Boolean, stopped: (() -> Unit)? = null) {
        val token = generation.current() ?: return
        worker.post {
            if (!generation.owns(token)) return@post
            wanted = value
            player?.takeIf { ready }?.let { mp -> guarded(token) { syncPlaying(mp, token) } }
            if (!value && stopped != null) main.post {
                if (generation.owns(token)) stopped()
            }
        }
    }

    fun seek(delta: Int) {
        val token = generation.current() ?: return
        worker.post {
            if (!generation.owns(token)) return@post
            val mp = player
            if (mp == null || !ready) {
                position.shift(delta)
            } else guarded(token) {
                position.shift(delta, mp.currentPosition, mp.duration)?.let { seekTo(mp, token, it) }
            }
        }
    }

    fun close(afterRelease: () -> Unit) {
        if (!generation.close()) return
        worker.post {
            release()
            main.post { afterRelease() }
            thread.quitSafely()
        }
    }

    private fun owns(token: Long, mp: MediaPlayer) = generation.owns(token) && player === mp

    private fun guarded(token: Long, block: () -> Unit) {
        try { block() } catch (_: Exception) { fail(token) }
    }

    private fun currentPosition(): Int =
        position.carry(if (ready) runCatching { player?.currentPosition }.getOrNull() else null)

    private fun seekTo(mp: MediaPlayer, token: Long, target: Int) {
        mp.seekTo(target)
        seekTimeout?.let(worker::removeCallbacks)
        seekTimeout = Runnable { if (owns(token, mp)) fail(token) }
            .also { worker.postDelayed(it, 20_000) }
    }

    private fun syncPlaying(mp: MediaPlayer, token: Long) {
        if (wanted && !mp.isPlaying) mp.start()
        if (!wanted && mp.isPlaying) mp.pause()
        clock?.let(worker::removeCallbacks)
        clock = null
        publish(mp, token)
        if (mp.isPlaying) {
            val tick = object : Runnable {
                override fun run() {
                    if (!owns(token, mp)) return
                    guarded(token) {
                        publish(mp, token)
                        if (mp.isPlaying) worker.postDelayed(this, 250)
                    }
                }
            }
            clock = tick
            worker.postDelayed(tick, 250)
        }
    }

    private fun publish(mp: MediaPlayer, token: Long) =
        post(token, Snapshot(mp.currentPosition, mp.duration, preparing = false, playing = mp.isPlaying))

    private fun post(token: Long, snapshot: Snapshot) {
        main.post { if (generation.owns(token)) report(snapshot) }
    }

    private fun fail(token: Long) {
        release()
        main.post { if (generation.owns(token)) finished(true) }
    }

    private fun release() {
        clock?.let(worker::removeCallbacks)
        timeout?.let(worker::removeCallbacks)
        seekTimeout?.let(worker::removeCallbacks)
        clock = null
        timeout = null
        seekTimeout = null
        ready = false
        val old = player
        player = null // even a queued callback cannot regain ownership
        runCatching { old?.release() }  // legal while preparing; never stop() an unprepared player
    }

    companion object {
        fun audioAttributes(ear: Boolean) = android.media.AudioAttributes.Builder()
            .setUsage(if (ear) android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION
                else android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}
