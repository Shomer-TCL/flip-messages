package com.shomer.messages.data

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

internal class RestoreTooLarge : IOException()

internal class RestoreGate {
    private val restoring = AtomicBoolean()
    fun enter() = restoring.compareAndSet(false, true)
    fun leave() = restoring.set(false)
}

/** Counts ZIP entries, expanded bytes and loaded records, symmetrically on export and restore. */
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

    private fun beginEntry(limit: Long): Entry {
        checkCancelled()
        if (++entries > maxEntries) throw RestoreTooLarge()
        return Entry(limit)
    }

    private inner class Entry(private val limit: Long) {
        private var used = 0L
        val remaining: Long get() = minOf(limit - used, maxBytes - bytes)

        fun account(amount: Int) {
            if (amount.toLong() > remaining) throw RestoreTooLarge()
            used += amount
            bytes += amount
        }
    }

    fun entry(source: InputStream, maxEntryBytes: Long): InputStream {
        val entry = beginEntry(maxEntryBytes)
        return object : InputStream() {
            override fun read(): Int {
                checkCancelled()
                val value = source.read()
                if (value >= 0) entry.account(1)
                return value
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                checkCancelled()
                // Read at most one byte past the limit so exact-limit entries can end at EOF.
                val request = minOf(length.toLong(), entry.remaining + 1).coerceAtLeast(1).toInt()
                return source.read(buffer, offset, request).also {
                    if (it > 0) entry.account(it)
                }
            }
        }
    }

    /** Count bytes before deflation and before writing the over-budget buffer. */
    fun entryOutput(destination: OutputStream, maxEntryBytes: Long): OutputStream {
        val entry = beginEntry(maxEntryBytes)
        return object : OutputStream() {
            override fun write(value: Int) {
                checkCancelled()
                entry.account(1)
                destination.write(value)
            }

            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                require(offset >= 0 && length >= 0 && offset <= buffer.size - length)
                checkCancelled()
                entry.account(length)
                destination.write(buffer, offset, length)
            }

            override fun flush() = destination.flush()
        }
    }
}
