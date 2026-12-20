package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSearchEmptyStateTest {
    private fun source(relative: String) = listOf(File(relative), File("app/$relative"))
        .first { it.isFile }.readText()

    @Test fun submittedMissShowsLocalizedEmptyStateAndRestoresEntryFocus() {
        val search = source("src/main/kotlin/com/shomer/messages/ui/SettingsSearchActivity.kt")
            .substringAfter("fun search(")
            .substringBefore("list.setOnItemClickListener")
        val emptyLabel = source("src/main/res/layout/activity_search.xml")
            .substringAfter("android:id=\"@+id/emptyLabel\"")
            .substringBefore("/>")
        assertTrue(emptyLabel.contains("android:text=\"@string/no_results\""))
        assertTrue(emptyLabel.contains("android:visibility=\"gone\""))
        assertTrue(search.contains("b.emptyLabel.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE"))
        assertTrue(search.contains("list.visibility = if (shown.isEmpty()) View.GONE else View.VISIBLE"))
        assertTrue(search.contains("if (shown.isEmpty() && focusResults) b.searchInput.requestFocus()"))
    }
}
