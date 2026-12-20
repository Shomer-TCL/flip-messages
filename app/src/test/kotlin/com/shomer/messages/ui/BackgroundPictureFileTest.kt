package com.shomer.messages.ui

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackgroundPictureFileTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun resultDoesNotFallBackToCommonWhenConversationWasLost() {
        assertNull(backgroundPictureTarget(null, false, false))
        assertNull(backgroundPictureTarget(-1L, false, false))
        assertEquals(7L, backgroundPictureTarget(7L, false, false))
        assertEquals(-1L, backgroundPictureTarget(7L, true, false))
        assertEquals(-2L, backgroundPictureTarget(7L, false, true))
    }

    @Test fun successfulCopyReplacesOldPictureOnlyAfterValidation() {
        val old = folder.newFile("background").apply { writeText("before") }
        assertTrue(stageBackgroundPicture(old, { ByteArrayInputStream("after".toByteArray()) }, {}) { pending ->
            assertEquals("before", old.readText())
            pending.readText() == "after"
        })
        assertEquals("after", old.readText())
        assertEquals(listOf("background"), folder.root.list()!!.toList())
    }

    @Test fun missingEmptyOrInvalidInputLeavesInstalledPictureAlone() {
        val old = folder.newFile("background").apply { writeText("before") }
        assertFalse(stageBackgroundPicture(old, { null }, {}) { true })
        assertFalse(stageBackgroundPicture(old, { ByteArrayInputStream(byteArrayOf()) }, {}) { true })
        assertFalse(stageBackgroundPicture(old, { ByteArrayInputStream(byteArrayOf(1)) }, {}) { false })
        assertEquals("before", old.readText())
        assertEquals(listOf("background"), folder.root.list()!!.toList())
    }

    @Test fun partialStreamFailureAndCancellationLeaveNoStagedFile() {
        val old = folder.newFile("background").apply { writeText("before") }
        val interrupted = object : InputStream() {
            private var sent = false
            override fun read(): Int = throw IOException("unused")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (sent) throw IOException("provider disconnected")
                sent = true
                b[off] = 65
                return 1
            }
        }
        val disconnected = runCatching { stageBackgroundPicture(old, { interrupted }, {}) { true } }
        assertTrue(disconnected.exceptionOrNull() is IOException)
        val cancelled = runCatching {
            stageBackgroundPicture(old, { ByteArrayInputStream(byteArrayOf(1)) },
                { throw InterruptedException("cancelled") }) { true }
        }
        assertTrue(cancelled.exceptionOrNull() is InterruptedException)
        assertEquals("before", old.readText())
        assertEquals(listOf("background"), folder.root.list()!!.toList())
    }
}
