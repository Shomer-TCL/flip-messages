package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaPickerAccessibilityWiringTest {
    private fun source(path: String) = listOf(File(path), File("app/$path"))
        .first { it.isFile }.readText()

    @Test fun everyBoundCellLabelsMediaPositionAndPickStateWithoutChangingKeyAuthority() {
        val picker = source("src/main/kotlin/com/shomer/messages/ui/MediaPickerDialog.kt")
        val bind = picker.substringAfter("override fun getView(").substringBefore("val grid =")
        val state = bind.substringAfter("val n = selected.indexOfFirst").substringBefore("img.dispose()")
        assertTrue(state.contains("it.video && n >= 0 -> R.string.media_a11y_video_picked"))
        assertTrue(state.contains("it.video -> R.string.media_a11y_video"))
        assertTrue(state.contains("n >= 0 -> R.string.media_a11y_photo_picked"))
        assertTrue(state.contains("else -> R.string.media_a11y_photo"))
        assertTrue(state.contains("}, p + 1)"))
        assertTrue(state.contains("root.contentDescription = if (it.video)"))
        assertTrue(state.contains("R.string.media_a11y_with_duration, itemLabel, duration"))
        assertTrue(state.contains("} else {\n                    itemLabel"))
        assertTrue(bind.contains("root.tag = MediaPickerCell(generation, it.id, it.video)"))
        assertTrue(picker.contains("activation.finish(edge, cell, event.isCanceled)"))
    }
}
