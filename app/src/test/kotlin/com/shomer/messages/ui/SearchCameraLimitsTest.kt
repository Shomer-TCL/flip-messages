package com.shomer.messages.ui

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class SearchCameraLimitsTest {
    @Test fun searchRejectsOverflowInsteadOfSilentlyChangingWhatIsSearched() {
        assertNotNull(SearchScope.prefixQuery("א".repeat(SearchScope.MAX_QUERY_CHARS)))
        assertNull(SearchScope.prefixQuery("א".repeat(SearchScope.MAX_QUERY_CHARS + 1)))
        assertNotNull(SearchScope.prefixQuery(List(SearchScope.MAX_QUERY_TERMS) { "abc" }.joinToString(" ")))
        assertNull(SearchScope.prefixQuery(List(SearchScope.MAX_QUERY_TERMS + 1) { "abc" }.joinToString(" ")))
        assertEquals("\"שול*\" \"24*\"", SearchScope.prefixQuery("שול/24"))
    }

    @Test fun cameraUsesOneSourceLimitDraftBudgetAndReserve() {
        val mb = 1024L * 1024
        val budget = AttachmentStagingBudget
        assertEquals(48 * mb, budget.available(0, 256 * mb))
        assertEquals(14 * mb, budget.available(50 * mb, 256 * mb))
        assertEquals(2 * mb, budget.available(0, 10 * mb))
        assertEquals(0, budget.available(0, 7 * mb))
        assertTrue(budget.acceptsOutput(48 * mb, 0, 256 * mb))
        assertFalse(budget.acceptsOutput(48 * mb + 1L, 0, 256 * mb))
        assertFalse(budget.acceptsOutput(0, 0, 256 * mb))
    }

    @Test fun boundedCopyRefusesAStreamThatGrewPastTheCheckedSize() {
        val content = ByteArray(16 * 1024 + 1)
        val destination = ByteArrayOutputStream()
        try {
            copyWithinLimit(content.inputStream(), destination, 16L * 1024)
            fail("oversized camera output must not produce a complete attachment")
        } catch (_: IOException) {
            assertEquals(16 * 1024, destination.size())
        }
    }

    @Test fun advisoryCameraLimitsAndHiddenWindowPolicyReachActualEntryPoints() {
        val root = if (File("src/main").exists()) File(".") else File("app")
        fun source(name: String) =
            root.resolve("src/main/kotlin/com/shomer/messages/ui/$name.kt").readText()
        val search = source("SearchActivity")
        assertTrue(search.contains("if (hiddenOnly) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)"))
        assertTrue(search.indexOf("FLAG_SECURE") < search.indexOf("setContentView("))
        val searchCall = search.indexOf("repo.db.messages().search(")
        assertTrue(searchCall >= 0)
        assertTrue(search.indexOf("if (fts == null)") in 0 until searchCall)
        val camera = source("CameraCapture")
        assertTrue(camera.contains("putExtra(MediaStore.EXTRA_SIZE_LIMIT, room)"))
        assertTrue(camera.contains("if (video) putExtra(MediaStore.EXTRA_DURATION_LIMIT,"))
        assertTrue(camera.contains("copyWithinLimit(input, output, limit)"))
        assertFalse(camera.contains("renameTo("))
    }
}
