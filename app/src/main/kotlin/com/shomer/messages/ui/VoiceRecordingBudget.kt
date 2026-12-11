package com.shomer.messages.ui

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import com.shomer.messages.util.AttachLimits
import com.shomer.messages.util.CarrierMms
import com.shomer.messages.util.Prefs
import java.io.File

internal object VoiceRecordingBudget {
    const val MIN_BYTES = 24L * 1024
    const val SEAL_RESERVE = 12L * 1024
    private const val PDU_RESERVE = 50L * 1024
    private const val COMPRESSED_IMAGE_MIN = 60L * 1024

    fun available(
        context: Context,
        attachments: List<Triple<String, String, String>> = emptyList(),
        text: String = ""
    ): Long {
        if (attachments.size >= AttachLimits.MAX_ITEMS) return 0
        val originalImages = Prefs.get(context).imageCompress == "original"
        val used = attachments.sumOf { (path, mime) ->
            val bytes = File(path).length()
            if (!originalImages && mime.startsWith("image/") && !mime.equals("image/gif", true)) {
                bytes.coerceAtMost(COMPRESSED_IMAGE_MIN)
            } else bytes
        }
        return remaining(CarrierMms.limits(context).maxBytes.toLong(), used, text.toByteArray().size.toLong())
    }

    /** Leave room for multipart headers, text, and finalizing the audio container. */
    fun remaining(carrierBytes: Long, attachmentBytes: Long, bodyBytes: Long): Long {
        val forMedia = (carrierBytes - PDU_RESERVE).coerceAtLeast(0)
        if (attachmentBytes >= forMedia) return 0
        val afterAttachments = forMedia - attachmentBytes
        return if (bodyBytes >= afterAttachments) 0 else afterAttachments - bodyBytes
    }
}


/** A phone call or higher-priority capture may mute our still-active recorder. */
internal fun MediaRecorder.captureSilenced(): Boolean =
    Build.VERSION.SDK_INT >= 29 &&
        runCatching { activeRecordingConfiguration?.isClientSilenced == true }.getOrDefault(false)
