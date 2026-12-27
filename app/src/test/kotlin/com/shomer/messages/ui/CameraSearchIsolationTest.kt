package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class CameraSearchIsolationTest {
    @Test fun pendingCameraReferenceCanNameOnlyAnExactStagingLeaf() {
        assertEquals(CameraPending("capture_123.jpg", "thread:8:2"),
            CameraPending.validate("capture_123.jpg", "thread:8:2"))
        assertTrue(CameraPending.validate("capture_8.mp4", "new:0")!!.video)
        listOf("../capture_123.jpg", "/capture_123.jpg", "nested/capture_123.jpg",
            "attachment_123.jpg", "capture_123.png", "capture_123.jpg/").forEach {
            assertNull(it, CameraPending.validate(it, "thread:8:2"))
        }
        assertNull(CameraPending.validate("capture_123.jpg", ""))
    }

    @Test fun onlyOldStagingReferencesAreEligibleForPruning() {
        val week = 7L * 24 * 60 * 60 * 1000
        assertFalse(CameraPending.expired(1L, week + 1L))
        assertTrue(CameraPending.expired(1L, week + 2L))
        assertFalse(CameraPending.expired(0L, week + 2L))
        assertFalse(CameraPending.expired(week, 1L))
    }

    private fun source(name: String): String {
        val root = if (File("src/main").exists()) File(".") else File("app")
        return root.resolve("src/main/kotlin/com/shomer/messages/ui/$name.kt").readText()
    }

    @Test fun cameraUsesPerActivityStateAndOwnersRatherThanSharedCaptureSlots() {
        val camera = source("CameraCapture")
        assertFalse(camera.contains("getSharedPreferences"))
        assertTrue(camera.contains("File.createTempFile(\"capture_\""))
        assertTrue(camera.contains("pending ?: return null"))
        assertTrue(camera.contains("owner() != captured.owner"))
        assertTrue(camera.contains("owner() == captured.owner"))
        for (name in listOf("ComposeActivity", "ThreadActivity")) {
            val activity = source(name)
            assertTrue(activity.contains("private val cameraCapture = CameraCapture()"))
            assertTrue(activity.contains("cameraCapture.restore(savedInstanceState)"))
            assertTrue(activity.contains("cameraCapture.save(outState)"))
            assertTrue(activity.contains("prefs.storedDraft("))
            assertFalse(activity.contains("cameraOutPath"))
        }
    }

    @Test fun searchScrubsOnTableInvalidationAndChecksExactVisibleMessageBeforeOpening() {
        val search = source("SearchActivity")
        assertTrue(search.contains("invalidationTrackerFlow(\"conversations\", \"messages\")"))
        assertTrue(search.contains("resultList.visibility = View.INVISIBLE"))
        assertTrue(search.contains("resultList.itemAnimator = null"))
        assertTrue(search.contains("val (combined, titles) = repo.db.withTransaction"))
        assertTrue(search.contains("searchVisibleById(row.convoId, row.id, hiddenOnly,"))
        assertTrue(search.contains("message == row"))
        val refresh = search.substringAfter("private fun refreshVisibleResults()")
            .substringBefore("private fun restoreResultFocusIfReady()")
        assertTrue(refresh.contains("focusedResultId()?.let(resultFocus::restore)"))
        assertTrue(refresh.contains("run(term, keepRestore = true)"))
    }
}
