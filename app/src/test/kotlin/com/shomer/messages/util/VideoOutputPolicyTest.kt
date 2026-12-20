package com.shomer.messages.util

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoOutputPolicyTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun parallelOutputReservationsDoNotOverwriteEachOther() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val files = pool.invokeAll(List(24) { Callable { VideoOutputPolicy.reserve(temporary.root, "vc_")!! } })
                .map { it.get() }
            assertEquals(24, files.map { it.canonicalPath }.toSet().size)
            assertTrue(files.all { it.exists() && it.length() == 0L })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun overBudgetAndEmptyCandidatesAreRemoved() {
        val empty = temporary.newFile()
        assertNull(VideoOutputPolicy.keepWithinBudget(empty, 2))
        assertFalse(empty.exists())
        val retry = temporary.newFile().apply { writeBytes(byteArrayOf(3, 2, 1)) }
        assertNull(VideoOutputPolicy.keepWithinBudget(retry, 2))
        assertFalse(retry.exists())
        val valid = temporary.newFile().apply { writeBytes(byteArrayOf(3, 2)) }
        assertEquals(valid, VideoOutputPolicy.keepWithinBudget(valid, 2))
        assertArrayEquals(byteArrayOf(3, 2), valid.readBytes())
    }

    @Test fun aTrackHeaderWithoutActualAudioCannotReplaceSource() {
        assertFalse(VideoOutputPolicy.sourceAudioPreserved(true, false))
        assertTrue(VideoOutputPolicy.sourceAudioPreserved(true, true))
        assertTrue(VideoOutputPolicy.sourceAudioPreserved(false, false))
    }
}
