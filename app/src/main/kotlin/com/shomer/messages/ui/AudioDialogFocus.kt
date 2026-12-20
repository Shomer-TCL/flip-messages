package com.shomer.messages.ui

import android.app.Activity
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/** Main-looper audio focus and routing. Preparing or browsing alone never changes system audio. */
internal class AudioDialogFocus(
    private val activity: Activity,
    private val lost: () -> Unit
) {
    private val manager = activity.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var focusSerial = 0L
    private var abandon: (() -> Unit)? = null
    private var restoreRoute: (() -> Unit)? = null

    @Suppress("DEPRECATION")
    fun request(ear: Boolean): Boolean {
        end()
        val am = manager ?: return false
        if (am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_RINGTONE) return false
        val serial = ++focusSerial
        val listener = AudioManager.OnAudioFocusChangeListener { change ->
            if (change < 0) main.post {
                if (serial == focusSerial && abandon != null) lost()
            }
        }
        var release: (() -> Unit)? = null
        val granted = runCatching {
            if (Build.VERSION.SDK_INT >= 26) {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(AudioPlaybackSession.audioAttributes(ear))
                    .setWillPauseWhenDucked(true)
                    .setOnAudioFocusChangeListener(listener, main)
                    .build()
                release = { am.abandonAudioFocusRequest(request) }
                am.requestAudioFocus(request)
            } else {
                release = { am.abandonAudioFocus(listener) }
                am.requestAudioFocus(listener,
                    if (ear) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            }
        }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        if (granted != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            runCatching { release?.invoke() }
            return false
        }
        abandon = release
        if (!ear) return true
        // Only own the changes we made. If a call or another app changes the
        // mode or route, don't restore a stale global setting over it.
        val oldMode = am.mode
        val oldSpeaker = am.isSpeakerphoneOn
        val oldVolume = activity.volumeControlStream
        restoreRoute = {
            runCatching {
                if (am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                    if (!am.isSpeakerphoneOn) am.isSpeakerphoneOn = oldSpeaker
                    am.mode = oldMode
                }
                if (activity.volumeControlStream == AudioManager.STREAM_VOICE_CALL) {
                    activity.volumeControlStream = oldVolume
                }
            }
        }
        return runCatching {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.isSpeakerphoneOn = false
            activity.volumeControlStream = AudioManager.STREAM_VOICE_CALL
            true
        }.getOrElse {
            end()
            false
        }
    }

    fun end() {
        ++focusSerial
        restoreRoute?.invoke()
        restoreRoute = null
        runCatching { abandon?.invoke() }
        abandon = null
    }
}
