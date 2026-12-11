package com.shomer.messages.data

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

internal class RestoreTooLarge : IOException()

internal class RestoreGate {
    private val restoring = AtomicBoolean()
    fun enter() = restoring.compareAndSet(false, true)
    fun leave() = restoring.set(false)
}

/** Counts expanded bytes, including ignored and manifest entries. */
internal class RestoreBudget(
    private val maxBytes: Long = 512L * 1024 * 1024,
    private val maxEntries: Int = 20_000,
    private val maxRecords: Int = 80_000,
    private val checkCancelled: () -> Unit = {}
) {
    private var bytes = 0L
    private var entries = 0
    private var records = 0

    fun record() {
        checkCancelled()
        if (++records > maxRecords) throw RestoreTooLarge()
    }

    fun entry(source: InputStream, maxEntryBytes: Long): InputStream {
        checkCancelled()
        if (++entries > maxEntries) throw RestoreTooLarge()
        return object : InputStream() {
            private var entryBytes = 0L

            private fun request(count: Int): Int {
                checkCancelled()
                // Read at most one byte past the limit so exact-limit entries can end at EOF.
                return minOf(count.toLong(), minOf(maxEntryBytes - entryBytes, maxBytes - bytes) + 1)
                    .coerceAtLeast(1).toInt()
            }

            override fun read(): Int {
                checkCancelled()
                val value = source.read()
                if (value >= 0) account(1)
                return value
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                return source.read(buffer, offset, request(length)).also {
                    if (it > 0) account(it)
                }
            }

            private fun account(amount: Int) {
                entryBytes += amount
                bytes += amount
                if (entryBytes > maxEntryBytes || bytes > maxBytes) throw RestoreTooLarge()
            }
        }
    }
}
