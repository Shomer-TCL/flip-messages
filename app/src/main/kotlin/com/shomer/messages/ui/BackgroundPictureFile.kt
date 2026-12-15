package com.shomer.messages.ui

import java.io.File
import java.io.IOException
import java.io.InputStream

/** A failed read or validation never truncates the installed background. */
internal fun stageBackgroundPicture(
    destination: File,
    openSource: () -> InputStream?,
    checkActive: () -> Unit,
    accepts: (File) -> Boolean
): Boolean {
    val folder = destination.parentFile ?: return false
    if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) return false
    val stage = File.createTempFile(".background-", ".pending", folder)
    try {
        val source = openSource() ?: return false
        source.use { input ->
            stage.outputStream().use { out ->
                var total = 0L
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    checkActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) throw IOException("picture source did not advance")
                    total += count
                    if (total > 32L * 1024 * 1024) return false
                    out.write(buffer, 0, count)
                }
                if (total == 0L) return false
            }
        }
        if (!accepts(stage)) return false
        checkActive()
        // Both files are private and share a parent. A failed rename leaves
        // the old file intact; do not unlink it to retry.
        return stage.renameTo(destination)
    } finally {
        stage.delete()
    }
}

internal fun backgroundPictureTarget(
    pendingConversationId: Long?, common: Boolean, dark: Boolean
): Long? = when {
    dark -> -2L
    common -> -1L
    else -> pendingConversationId?.takeIf { it > 0 }
}
