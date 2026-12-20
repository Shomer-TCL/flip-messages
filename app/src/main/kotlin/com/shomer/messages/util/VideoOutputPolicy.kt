package com.shomer.messages.util

import java.io.File
import java.io.IOException

internal object VideoOutputPolicy {
    fun reserve(cache: File, prefix: String): File? = try {
        File.createTempFile(prefix, ".mp4", cache)
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    fun sourceAudioPreserved(hasSourceAudio: Boolean, wroteAudioSamples: Boolean): Boolean =
        !hasSourceAudio || wroteAudioSamples

    fun keepWithinBudget(candidate: File, budget: Long): File? {
        if (candidate.length() in 1..budget) return candidate
        candidate.delete()
        return null
    }
}
