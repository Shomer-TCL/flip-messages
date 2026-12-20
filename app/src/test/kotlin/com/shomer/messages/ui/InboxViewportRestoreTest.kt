package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InboxViewportRestoreTest {
    @Test fun delayedNonemptyListConsumesUntouchedRestoreOnlyOnce() {
        val restore = InboxViewportRestore<String>()
        restore.remember("saved viewport", 42L)
        assertNull(restore.takeWhenReady(false))
        assertEquals(InboxViewportRestore.Snapshot("saved viewport", 42L), restore.takeWhenReady(true))
        assertNull(restore.takeWhenReady(true))
    }

    @Test fun navigationBeforeDataArrivesDiscardsBothFields() {
        val restore = InboxViewportRestore<String>()
        restore.remember("saved viewport", 42L)
        restore.discard()
        assertNull(restore.takeWhenReady(true))
        restore.remember(null, 42L)
        assertNull(restore.takeWhenReady(true))
    }

    @Test fun inboxNavigationAndNoticeOfNewArrivalsInvalidatePendingRestore() {
        val path = "src/main/kotlin/com/shomer/messages/ui/MainActivity.kt"
        val source = listOf(File(path), File("app/$path")).first { it.isFile }.readText()
        val navigation = source.substringAfter("override fun dispatchKeyEvent(event: KeyEvent)")
            .substringBefore("if (softkeys?.handleKey")
        assertTrue(navigation.contains("KeyEvent.KEYCODE_BACK"))
        assertTrue(navigation.contains("KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT"))
        assertTrue(navigation.contains("savedInboxViewport.discard()"))
        val arrivals = source.substringAfter("if (generation > arrivals.getLong(")
            .substringBefore("arrivals.edit().putLong")
        assertTrue(arrivals.contains("savedInboxViewport.discard()"))
        assertTrue(source.contains("takeWhenReady(list.isNotEmpty() && !scrollTopOnNextLoad)"))
    }
}
