package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TonePickerRetentionTest {
    private val catalog = listOf("", "silent", "__file__", "content://fixture/catalog")
    private val custom = "content://fixture/custom"

    @Test fun reopeningKeepsAnUnlistedToneWithoutMovingTheThreeShortcuts() {
        val original = tonePickerSelection(catalog, custom)
        assertEquals(TonePickerSelection(3, true), original)
        val rows = catalog.toMutableList().apply { add(original.index, custom) }
        assertEquals(catalog.take(3), rows.take(3))
        assertEquals(custom, tonePickerValue(rows, original.index, custom))
        assertEquals(TonePickerSelection(3, false), tonePickerSelection(rows, custom))
    }

    @Test fun knownChoicesStaySelectedAndOnlyInvalidIndexFallsBackToCurrent() {
        for ((index, tone) in catalog.withIndex()) {
            assertEquals(TonePickerSelection(index, false), tonePickerSelection(catalog, tone))
            assertEquals(tone, tonePickerValue(catalog, index, custom))
        }
        assertEquals(custom, tonePickerValue(catalog, -1, custom))
    }

    @Test fun dialogKeepsCurrentWithoutTryingToPreviewTheRetentionRow() {
        val path = "src/main/kotlin/com/shomer/messages/ui/TonePicker.kt"
        val code = listOf(File(path), File("app/$path")).first { it.isFile }.readText()
        assertTrue(code.contains("labels.add(initial.index, activity.getString(R.string.tone_keep_current))"))
        assertTrue(code.contains("values.add(initial.index, current)"))
        assertTrue(code.contains("if (which == preserveRow) return@setSingleChoiceItems"))
        assertTrue(code.contains("onPicked(tonePickerValue(values, selected, current))"))
    }
}
