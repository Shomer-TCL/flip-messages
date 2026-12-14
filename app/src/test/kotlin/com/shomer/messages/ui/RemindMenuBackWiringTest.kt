package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemindMenuBackWiringTest {
    @Test fun backAndCancelReturnToReminderListButOrdinaryDismissDoesNot() {
        val path = "src/main/kotlin/com/shomer/messages/ui/RemindMe.kt"
        val menu = listOf(File(path), File("app/$path")).first { it.isFile }.readText()
            .substringAfter("private fun itemMenu")
            .substringBefore("private suspend fun previewOrNull")
        val handler = menu.substringAfter("val returnToList =").substringBefore("AlertDialog.Builder")
        assertTrue(handler.contains("if (!activity.isFinishing && !activity.isDestroyed) showList(activity)"))
        assertTrue(menu.contains(".setNegativeButton(android.R.string.cancel) { _, _ -> returnToList() }"))
        assertTrue(menu.contains(".setOnCancelListener { returnToList() }"))
        assertFalse(menu.contains(".setOnDismissListener"))
    }
}
