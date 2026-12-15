package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSearchScreenTitleTest {
    private fun source(relative: String) = listOf(File(relative), File("app/$relative"))
        .first { it.isFile }.readText()
    private val search = source("src/main/kotlin/com/shomer/messages/ui/SettingsSearchActivity.kt")

    @Test fun everyIndexedScreenUsesItsOrdinarySettingsHeading() {
        val direct = source("src/main/kotlin/com/shomer/messages/ui/settings/Settings.kt")
        val headings = Regex("""openXml\(R\.xml\.(\w+), R\.string\.(\w+)\)""")
            .findAll(direct).associate { it.groupValues[1] to it.groupValues[2] } +
            ("preferences" to "st_settings")
        val screenList = search.substringAfter("val screens =").substringBefore(" in screens)")
        val indexed = Regex("""R\.xml\.(\w+) to R\.string\.(\w+)""")
            .findAll(screenList).map { it.groupValues[1] to it.groupValues[2] }.toList()
        assertEquals(listOf("preferences", "preferences_advanced", "preferences_advanced_display",
            "preferences_messages", "preferences_delivery", "preferences_message_color",
            "preferences_mms_advanced", "preferences_softkeys", "preferences_notifications",
            "preferences_appearance", "preferences_blocked", "preferences_storage",
            "preferences_backup"), indexed.map { it.first })
        for ((xml, title) in indexed) assertEquals(headings.getValue(xml), title)
    }

    @Test fun openingAnIndexedSettingCarriesScreenHeadingAndExistingFocusKey() {
        assertTrue(search.contains("Entry(id, screenTitle, key, title,"))
        val route = search.substringAfter("list.setOnItemClickListener")
            .substringBefore("b.searchInput.setOnEditorActionListener")
        assertTrue(route.contains("ARG_XML, e.xml"))
        assertTrue(route.contains("ARG_TITLE, e.screenTitle"))
        assertTrue(route.contains("\"focus_preference\", e.key"))
    }
}
