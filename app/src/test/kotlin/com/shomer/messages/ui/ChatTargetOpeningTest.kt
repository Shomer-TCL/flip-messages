package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ChatTargetOpeningTest {
    @Test fun backWhileLoadingRefusesLateResultsAndDoubleCancel() {
        val old = ChatTargetOpening()
        assertTrue(old.close())
        assertFalse(old.publish())
        assertFalse(old.close())
        assertFalse(old.isOpen)

        val next = ChatTargetOpening()
        assertTrue(next.publish())
        assertFalse(old.publish())
        assertTrue(next.isOpen)
    }

    @Test fun publicationAndFinishAreOneShot() {
        val opening = ChatTargetOpening()
        assertTrue(opening.publish())
        assertFalse(opening.publish())
        assertTrue(opening.close())
        assertFalse(opening.close())
        assertFalse(opening.publish())
    }

    @Test fun visibleChooserOwnsBackBeforeIoAndResultDoesNotRefocusOrReopen() {
        val path = "kotlin/com/shomer/messages/ui/ChatTargetPicker.kt"
        val source = listOf(File("src/main/$path"), File("app/src/main/$path"))
            .first { it.isFile }.readText()
        val cancel = source.indexOf("p.dialog.setOnCancelListener { finish(onCancel) }")
        val show = source.indexOf("p.show()")
        val load = source.indexOf("load = activity.lifecycleScope.launch")
        assertTrue(cancel >= 0 && show > cancel && load > show)
        val worker = source.substring(load)
            .substringBefore("/** One row styled like a chat card")
        assertTrue(worker.contains("catch (e: CancellationException)"))
        assertTrue(worker.indexOf("!opening.publish()") in 0 until worker.indexOf("rows.addAdapter(chats)"))
        assertFalse(worker.contains("requestFocus()"))
        assertFalse(worker.contains("p.show()"))
    }
}
