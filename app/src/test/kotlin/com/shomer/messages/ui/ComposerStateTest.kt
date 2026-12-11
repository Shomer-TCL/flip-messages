package com.shomer.messages.ui

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ComposerStateTest {
    @Test fun boundedCopyAcceptsTheExactLimit() {
        val source = byteArrayOf(1, 2, 3)
        val output = ByteArrayOutputStream()
        assertEquals(3L, copyWithinLimit(ByteArrayInputStream(source), output, 3L))
        assertArrayEquals(source, output.toByteArray())
    }

    @Test fun boundedCopyNeverWritesPastLimit() {
        val output = ByteArrayOutputStream()
        val input = ByteArrayInputStream(ByteArray(20000))
        assertThrows(IOException::class.java) { copyWithinLimit(input, output, 18000L) }
        assertEquals(16384, output.size())
    }

    @Test fun boundedCopyChecksCancellationBeforeWriting() {
        val output = ByteArrayOutputStream()
        assertThrows(InterruptedException::class.java) {
            copyWithinLimit(ByteArrayInputStream(byteArrayOf(1)), output, 3L) { throw InterruptedException() }
        }
        assertEquals(0, output.size())
    }

    @Test fun clearingAcceptedSnapshotPreservesLaterAttachments() {
        val current = mutableListOf("sent.mp3", "added-later.jpg")
        removeSubmitted(current, listOf("sent.mp3", "removed-earlier.png"))
        assertEquals(listOf("added-later.jpg"), current)
    }
}
