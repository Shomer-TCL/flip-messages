package com.shomer.messages.data

import java.io.InputStream
import java.io.OutputStream

internal object IncomingMmsCache {
    const val MAX_BYTES = 48L * 1024 * 1024
    private val filename = Regex("""m([1-9][0-9]*)_p([1-9][0-9]*)(?:_repair-?[0-9]+)?\.[a-zA-Z0-9]{1,12}""")

    fun providerPartId(name: String, messageId: Long): Long? {
        val match = filename.matchEntire(name) ?: return null
        if (match.groupValues[1].toLongOrNull() != messageId) return null
        return match.groupValues[2].toLongOrNull()
    }

    fun sameBytes(local: InputStream, provider: InputStream, bytes: Long): Boolean {
        val comparison = ByteArray(8192)
        return consumeExact(local, bytes) { block, size ->
            provider.fill(comparison, size) && (0 until size).all { block[it] == comparison[it] }
        } && provider.read() == -1
    }

    fun copyExact(input: InputStream, output: OutputStream, bytes: Long): Boolean =
        consumeExact(input, bytes) { block, size -> output.write(block, 0, size); true }

    private inline fun consumeExact(input: InputStream, bytes: Long, consume: (ByteArray, Int) -> Boolean): Boolean {
        if (bytes !in 1..MAX_BYTES) return false
        val block = ByteArray(8192)
        var remaining = bytes
        while (remaining != 0L) {
            val size = minOf(block.size.toLong(), remaining).toInt()
            if (!input.fill(block, size) || !consume(block, size)) return false
            remaining -= size
        }
        return input.read() == -1
    }

    private fun InputStream.fill(block: ByteArray, size: Int): Boolean {
        var offset = 0
        while (offset < size) {
            val count = read(block, offset, size - offset)
            if (count <= 0) return false
            offset += count
        }
        return true
    }
}
