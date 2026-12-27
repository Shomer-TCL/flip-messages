package com.shomer.messages.data

import java.io.InputStream
import java.io.OutputStream

internal object NativeMmsRead {
    const val MAX_BYTES = 16L * 1024 * 1024
    const val MAX_TEXT = 1024 * 1024
    const val MAX_PARTS = 128
    const val AUTOMATIC = 1
    const val MANUAL = 2
    // Existing values 1/2 may also come from startup reconciliation; they
    // deliberately carry no authority to wake an archived conversation.
    const val NEW_AUTOMATIC = 3
    const val NEW_MANUAL = 4

    fun noticeMode(manual: Boolean, newArrival: Boolean): Int = when {
        newArrival && manual -> NEW_MANUAL
        newArrival -> NEW_AUTOMATIC
        manual -> MANUAL
        else -> AUTOMATIC
    }

    fun manualNotice(mode: Int) = mode == MANUAL || mode == NEW_MANUAL
    fun newArrivalNotice(mode: Int) = mode == NEW_AUTOMATIC || mode == NEW_MANUAL

    fun acceptPart(id: Long, count: Int, seen: MutableSet<Long>) =
        id > 0 && count < MAX_PARTS && seen.add(id)

    fun copy(input: InputStream, output: OutputStream, size: Long, remaining: Long): Boolean =
        size in 1L..minOf(remaining, MAX_BYTES) && AttachmentCompleteness.copyExact(input, output, size)

    fun sameBytes(a: InputStream, b: InputStream, length: Long): Boolean {
        val aa = java.io.DataInputStream(a)
        val bb = java.io.DataInputStream(b)
        val x = ByteArray(8192)
        val y = ByteArray(8192)
        var remaining = length
        while (remaining > 0L) {
            val n = minOf(x.size.toLong(), remaining).toInt()
            aa.readFully(x, 0, n)
            bb.readFully(y, 0, n)
            for (i in 0 until n) if (x[i] != y[i]) return false
            remaining -= n
        }
        return aa.read() == -1 && bb.read() == -1
    }

    fun isBodyText(kind: String) = kind == "text/plain" || kind == "text/html"

    fun matchesPduCount(expected: Int, actual: Int) = expected < 0 || actual == expected

    fun hasPayload(kinds: List<String>, subject: String, declaredSize: Long?) =
        kinds.any { it != "application/smil" } ||
            (subject.isNotBlank() && declaredSize == 0L)

    fun repairedBody(old: String, available: String, complete: Boolean) = when {
        complete || old.isBlank() || MmsStub.isStub(old) -> available
        available.contains(old) -> available
        else -> old
    }

    fun safeExtension(ext: String) = ext.length in 1..4 &&
        ext.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
}
