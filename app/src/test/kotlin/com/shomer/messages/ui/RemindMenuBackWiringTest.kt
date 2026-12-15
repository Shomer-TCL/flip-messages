package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemindMenuBackWiringTest {
    @Test fun backAndCancelReturnToReminderListButOrdinaryDismissDoesNot() {
        val path = "src/main/kotlin/com/shomer/messages/ui/RemindMe.kt"
        val source = listOf(File(path), File("app/$path")).first { it.isFile }.readText()
        val menu = source
            .substringAfter("private fun itemMenu")
            .substringBefore("private suspend fun previewOrNull")
        val handler = menu.substringAfter("val returnToList =").substringBefore("AlertDialog.Builder")
        assertTrue(handler.contains("showList(activity, request)"))
        val list = source.substringAfter("internal fun showList").substringBefore("private suspend fun loadList")
        // Back and Cancel use the same lifecycle-gated entry point as the main menu.
        assertTrue(list.contains("!activity.isFinishing && !activity.isDestroyed"))
        assertTrue(list.contains("lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)"))
        assertTrue(list.contains("if (!screenStarted()) return"))
        assertTrue(list.contains("request.canPresent(owner, screenStarted())"))
        assertTrue(menu.contains(".setNegativeButton(android.R.string.cancel) { _, _ -> returnToList() }"))
        assertTrue(menu.contains(".setOnCancelListener { returnToList() }"))
        assertFalse(menu.contains(".setOnDismissListener"))
    }
}
