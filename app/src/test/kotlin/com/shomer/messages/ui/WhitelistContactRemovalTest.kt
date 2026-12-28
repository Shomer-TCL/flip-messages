package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class WhitelistContactRemovalTest {
    @Test fun bothRemovalPathsWarnWhenContactAllowanceCanKeepChatAllowed() {
        val root = if (File("src/main").exists()) File(".") else File("app")
        val main = root.resolve("src/main/kotlin/com/shomer/messages/ui/ConvoMenus.kt").readText()
        val settings = root.resolve("src/main/kotlin/com/shomer/messages/ui/settings/ChatFilterScreens.kt").readText()
        assertTrue(main.contains("white && com.shomer.messages.util.Prefs.get(activity).chatFilterContacts"))
        assertTrue(main.contains("R.string.cf_leave_white_contacts_confirm"))
        assertTrue(settings.contains("whitelist && prefs.chatFilterMode == ChatFilter.WHITELIST && prefs.chatFilterContacts"))
        assertTrue(settings.contains("R.string.cf_leave_white_contacts_confirm"))
        assertTrue(settings.contains("repo.changeChatList(whitelist, listOf(entry), add = false)"))
    }
}
