package com.shomer.messages.ui

import java.io.InputStream
import java.security.MessageDigest

internal object VCardPreviewPolicy {
    private const val MAX_CARD_BYTES = 120_000
    const val MAX_EMBEDDED_IMAGE_BYTES = 96_000

    /** Read at most the budget plus one byte, never parse a truncated card. */
    fun readBounded(input: InputStream): ByteArray? {
        val buf = ByteArray(MAX_CARD_BYTES + 1)
        var total = 0
        while (total < buf.size) {
            val n = input.read(buf, total, buf.size - total)
            if (n < 0) break
            if (n == 0) {
                val one = input.read()
                if (one < 0) break
                buf[total++] = one.toByte()
            } else total += n
        }
        return if (total in 1..MAX_CARD_BYTES) buf.copyOf(total) else null
    }

    fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    /** Even relatively small compressed inputs may declare huge rasters. */
    fun imageSample(width: Int, height: Int, targetPx: Int): Int? {
        if (width !in 1..4096 || height !in 1..4096 || width.toLong() * height > 12_000_000L ||
            targetPx !in 1..192) return null
        val maxDimension = maxOf(width, height)
        var sample = 1
        while ((maxDimension + sample - 1) / sample > targetPx * 2) sample *= 2
        return sample
    }

    fun property(line: String): String =
        line.substringBefore(':', "").substringBefore(';').substringAfterLast('.')

    fun propertyValue(line: String): String = line.substringAfter(':', "").trim()
}
