package com.shomer.messages.data

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** A private Compose source is read in place and never moved or consumed by note adoption. */
internal object ComposeNoteSource {
    fun directPart(root: File, path: String): File? {
        val canonicalRoot = root.canonicalFile
        val source = File(path)
        // Existing parts are direct nonsymlink children, not URI paths or other app files.
        val expected = File(root.absoluteFile, source.name)
        if (source.absoluteFile != expected || source.canonicalFile != File(canonicalRoot, source.name))
            return null
        return source.takeIf { it.isFile && it.canRead() && it.length() > 0L }
    }

    /** Destination is owned by note staging. A short, changing or failed copy never gains a note row. */
    fun copy(source: File, destination: File) {
        val size = source.length()
        if (size <= 0L || source.canonicalFile == destination.canonicalFile) throw IOException("Invalid note source")
        source.inputStream().use { input ->
            FileOutputStream(destination).use { output ->
                val buffer = ByteArray(64 * 1024)
                var remaining = size
                while (remaining > 0L) {
                    val read = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    if (read <= 0) throw IOException("Incomplete note attachment")
                    output.write(buffer, 0, read)
                    remaining -= read.toLong()
                }
                if (input.read() != -1 || source.length() != size)
                    throw IOException("Note attachment changed during copy")
                output.fd.sync()
            }
        }
        if (destination.length() != size) throw IOException("Incomplete note archive")
    }
}
