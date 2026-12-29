package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaPickerRetryWiringTest {
    private fun source(path: String) = listOf(File(path), File("app/$path")).first { it.isFile }.readText()

    @Test fun sameTabRetriesOnlyItsVisibleCurrentReadFailure() {
        val src = source("src/main/kotlin/com/shomer/messages/ui/MediaPickerDialog.kt")
        val load = src.substringAfter("fun load(video: Boolean)").substringBefore("photosTab.setOnClickListener")
        val clear = load.indexOf("readFailed = false")
        val start = load.indexOf("requestPage(video, gen, null)")
        val page = src.substringAfter("fun requestPage(").substringBefore("fun load(video: Boolean)")
        val work = page.indexOf("queries.submit")
        val guard = page.indexOf("if (gen != generation || signal.isCanceled || !panel.dialog.isShowing) return@post")
        val accept = page.indexOf("readFailed = page == null")
        assertTrue(clear >= 0 && start > clear && work >= 0 && guard > work && accept > guard)
        assertTrue(load.contains("cancelQuery()"))
        assertTrue(src.contains("ArrayBlockingQueue(4)"))
        assertTrue(src.contains("ArrayBlockingQueue(24)"))
        assertTrue(src.contains("out.size <= PAGE_SIZE"))
        assertTrue(src.contains("if (videoTab || (readFailed && panel.dialog.isShowing)) load(false)"))
        assertTrue(src.contains("if (!videoTab || (readFailed && panel.dialog.isShowing)) load(true)"))
        assertFalse(load.contains("selected.clear()"))
    }

    @Test fun failureHintDescribesAnInPlaceRetry() {
        val strings = source("src/main/res/values/strings.xml")
        val error = strings.substringAfter("name=\"media_read_error\">").substringBefore("</string>")
        assertTrue(error.contains("Select this tab again to retry"))
        assertFalse(error.contains("reopen"))
    }
}
