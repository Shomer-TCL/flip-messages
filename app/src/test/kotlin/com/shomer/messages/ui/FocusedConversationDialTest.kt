package com.shomer.messages.ui

import com.shomer.messages.data.ConversationEntity
import com.shomer.messages.data.NotesChat
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class FocusedConversationDialTest {
    private val shown = ConversationEntity(id = 7L, convoKey = "phone-key", addresses = "+1 (212) 555-0101")

    @Test fun stillBoundNumberSurvivesOtherRowChangesButNotReplacedOrRemovedTarget() {
        assertEquals(shown.addresses, focusedConversationDialAddress(shown, shown.copy(unreadCount = 2)))
        assertNull(focusedConversationDialAddress(shown, null))
        assertNull(focusedConversationDialAddress(shown, shown.copy(id = 8)))
        assertNull(focusedConversationDialAddress(shown, shown.copy(convoKey = "other")))
        assertNull(focusedConversationDialAddress(shown, shown.copy(addresses = "2125550102")))
        assertNull(focusedConversationDialAddress(shown, shown.copy(hidden = true)))
    }

    @Test fun nonPhoneChatsNeverProduceTelTargets() {
        for (chat in listOf(shown.copy(isGroup = true), shown.copy(addresses = "2125550100|2125550101"),
            shown.copy(convoKey = NotesChat.KEY), shown.copy(addresses = "9@example.org"),
            shown.copy(addresses = "Unknown"), shown.copy(addresses = "---"))) {
            assertNull(focusedConversationDialAddress(chat, chat))
        }
        val service = shown.copy(addresses = "*123#")
        assertEquals("*123#", focusedConversationDialAddress(service, service))
    }

    @Test fun physicalCallReadsBoundHolderNotBareAdapterPosition() {
        val path = "kotlin/com/shomer/messages/ui/MainActivity.kt"
        val source = listOf(File("src/main/$path"), File("app/src/main/$path"))
            .first { it.isFile }.readText()
        val call = source.substringAfter("event.keyCode == KeyEvent.KEYCODE_CALL")
        assertTrue(call.contains("boundConversation"))
        assertTrue(call.contains("focusedConversationDialAddress(bound, current)"))
        assertTrue(call.contains("Intent.ACTION_DIAL"))
        assertFalse(call.contains("getChildAdapterPosition"))
        assertFalse(call.contains("Intent.ACTION_CALL"))
    }
}
