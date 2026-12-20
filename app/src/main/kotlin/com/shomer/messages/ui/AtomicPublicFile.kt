package com.shomer.messages.ui

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Stage in the destination directory so the final rename is on the same filesystem. */
internal class AtomicPublicFile private constructor(private val stage: File, val out: FileOutputStream) {
    @Synchronized
    fun publish(requestedName: String): File {
        if (out.channel.isOpen) throw IOException("close export before publishing")
        val clean = safeName(requestedName)
        val dot = clean.lastIndexOf('.').takeIf { it > 0 && it < clean.lastIndex }
        val stem = if (dot == null) clean else clean.substring(0, dot)
        val ext = if (dot == null) "" else clean.substring(dot)
        for (index in 0..4096) {
            val name = if (index == 0) clean else "${stem}_$index$ext"
            val dest = File(stage.parentFile, name)
            // Reserve with CREATE_NEW, never with exists() followed by open().
            // The only inode replaced by the atomic rename is our own empty
            // reservation. The user's existing export is never opened.
            if (!dest.createNewFile()) continue
            var published = false
            try {
                if (!stage.renameTo(dest)) throw IOException("could not publish export")
                published = true
                return dest
            } finally {
                if (!published) dest.delete()
            }
        }
        throw IOException("could not reserve an export name")
    }

    @Synchronized
    fun discard() {
        runCatching { out.close() }
        stage.delete()
    }

    companion object {
        fun open(folder: File): AtomicPublicFile {
            if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) {
                throw IOException("could not create export directory")
            }
            val stage = File.createTempFile(".flipmessages-", ".pending", folder)
            return try {
                AtomicPublicFile(stage, FileOutputStream(stage))
            } catch (e: Exception) {
                stage.delete()
                throw e
            }
        }

        internal fun safeName(name: String): String =
            name.map { if (it == '/' || it == '\\' || it.isISOControl()) '_' else it }.joinToString("")
                .trim().take(120).takeUnless { it.isBlank() || it == "." || it == ".." } ?: "file"
    }
}
