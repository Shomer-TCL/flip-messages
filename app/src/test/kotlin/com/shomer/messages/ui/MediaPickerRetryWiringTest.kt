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
        val start = load.indexOf("pool.execute")
        val guard = load.indexOf("if (gen != generation) return@post")
        val accept = load.indexOf("readFailed = list == null")
        assertTrue(clear >= 0 && start > clear && guard > start && accept > guard)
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
