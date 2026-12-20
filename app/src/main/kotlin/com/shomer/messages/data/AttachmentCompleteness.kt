package com.shomer.messages.data

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

internal class MissingMessageAttachment : IOException()

internal object AttachmentCompleteness {
    fun copyExact(input: InputStream, output: OutputStream, bytes: Long): Boolean {
        if (bytes <= 0) return false
        val buffer = ByteArray(8192)
        var left = bytes
        while (left > 0) {
            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n <= 0) return false
            output.write(buffer, 0, n)
            left -= n
        }
        return input.read() == -1
    }

    // IDs are stable and unique even when different originals used the same
    // displayed file name. This name is not shown to the user.
    fun archiveEntry(id: Long, basename: String) = "${id}_${basename.replace('\\', '_').replace('/', '_')}"
}
