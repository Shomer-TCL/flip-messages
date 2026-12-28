package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class AppearanceDeferralTest {
    @Test fun nestedOwnersAndDuplicateDestroyDismissReleaseAreSafe() {
        var rebuildChecks = 0
        val hold = AppearanceDeferral { rebuildChecks++ }
        val restore = hold.acquire()
        val other = hold.acquire()
        assertTrue(hold.active)
        restore()
        restore() // dialog dismissal + activity destruction
        assertTrue(hold.active)
        assertEquals(0, rebuildChecks)
        other()
        assertFalse(hold.active)
        assertEquals(1, rebuildChecks)
        other()
        assertEquals(1, rebuildChecks)
    }

    @Test fun durableRestoreGuardsBothThemeRebuildEntrancesUntilResult() {
        val base = source("ui/Base.kt")
        val rebuild = base.substringAfter("fun rebuildIfThemeChanged()").substringBefore("override fun onConfigurationChanged")
        val start = base.substringAfter("override fun onStart()").substringBefore("fun hideInputMode()")
        assertTrue(rebuild.contains("appearanceDeferral.active"))
        assertTrue(start.contains("!appearanceDeferral.active"))
        val settings = source("ui/settings/Settings.kt")
            .substringAfter("private fun restoreSettingsFrom(").substringBefore("private fun attachTaskDialog()")
        assertTrue(settings.indexOf("act.deferAppearanceRebuild()") in 0 until settings.indexOf("lifecycleScope.launch"))
        assertTrue(settings.indexOf("BackupHelper.restoreSettings(") > settings.indexOf("CoroutineStart.UNDISPATCHED"))
        assertTrue(settings.contains("deferAppearanceRefresh = true"))
        assertTrue(settings.contains(".setCancelable(false)"))
        assertTrue(settings.contains(".setOnDismissListener {"))
        assertTrue(settings.contains("override fun onDestroy"))
        assertTrue(settings.contains("releaseAppearance()"))
    }

    private fun source(path: String) = listOf(File("src/main/kotlin/com/shomer/messages/$path"),
        File("app/src/main/kotlin/com/shomer/messages/$path")).first { it.isFile }.readText()
}
