package com.shomer.messages.ui

import com.shomer.messages.ui.settings.keywordFocusIndex
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ProtectedKeywordsWiringTest {
    @Test fun keywordEditorOnlyAppearsInsideLockedMenu() {
        val root = packageSource("ui/settings/ChatFilterScreens.kt")
        val settings = packageSource("ui/settings/Settings.kt")
        val oldPreferences = source("src/main/res/xml/preferences_blocked.xml")
        assertTrue(root.contains("Row.KEYWORDS, getString(R.string.keywords_title)"))
        assertTrue(root.contains("Row.KEYWORDS -> startActivity(Intent(this, KeywordsActivity::class.java))"))
        assertFalse(settings.contains("open_keywords"))
        assertFalse(oldPreferences.contains("open_keywords"))
        // No direct unlocked XML navigation can render or modify the keyword list.
        val activity = packageSource("ui/settings/KeywordsActivity.kt")
        assertTrue(activity.contains("class KeywordsActivity : LockedListActivity()"))
        val manifest = source("src/main/AndroidManifest.xml")
        val className = "android:name=\".ui.settings.KeywordsActivity\""
        assertTrue(manifest.contains(className))
        val entry = manifest.substringAfter(className).substringBefore("/>")
        assertTrue(entry.contains("android:exported=\"false\""))
    }

    @Test fun loadingAndLateMutationCallbacksRequireTheLiveUnlockedScreen() {
        val activity = packageSource("ui/settings/KeywordsActivity.kt")
        val load = activity.substringAfter("override fun loadUnlocked()").substringBefore("override fun onStop()")
        assertTrue(load.indexOf("if (!hasUnlockedScreen()) return") in 0 until load.indexOf("repo.db.keywords().all()"))
        assertTrue(load.contains("request != generation || !hasUnlockedScreen()"))
        assertTrue(activity.contains("hasUnlockedScreen() && keyword in items"))
        assertTrue(activity.contains("k.isNotBlank() && hasUnlockedScreen()"))
        assertTrue(activity.contains("if (!owns(original) || original.id != changed.id) return"))
        assertTrue(activity.contains("if (owns(k))"))
        val stop = activity.substringAfter("override fun onStop()").substringBefore("private fun rememberFocus")
        assertTrue(stop.contains("activeDialog?.dismiss()"))
        assertTrue(stop.contains("loadJob?.cancel()"))
        assertTrue(stop.contains("adapter.submit(emptyList())"))
        assertTrue(stop.contains("binding.root.visibility = View.INVISIBLE"))
        assertTrue(activity.contains("window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)"))
        assertTrue(activity.contains("dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)"))
    }

    @Test fun keypadFocusKeepsExactRuleOrNearestRemainingPosition() {
        assertEquals(1, keywordFocusIndex(listOf(3L, 9L, 7L), 9L, 0))
        assertEquals(1, keywordFocusIndex(listOf(3L, 7L), 9L, 1))
        assertEquals(0, keywordFocusIndex(listOf(3L), 9L, 2))
        assertEquals(0, keywordFocusIndex(listOf(3L, 7L), 9L, -1))
        assertNull(keywordFocusIndex(emptyList(), 9L, 0))
    }

    private fun packageSource(name: String) = source("src/main/kotlin/com/shomer/messages/$name")
    private fun source(rel: String): String {
        val direct = File(rel)
        return if (direct.isFile) direct.readText() else File("app", rel).readText()
    }
}
