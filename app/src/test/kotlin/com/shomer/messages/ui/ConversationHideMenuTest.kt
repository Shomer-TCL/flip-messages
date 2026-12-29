package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ConversationHideMenuTest {
    private val root = if (File("src/main").exists()) File(".") else File("app")
    private fun source(name: String) = root.resolve("src/main/kotlin/com/shomer/messages/ui/$name.kt").readText()

    @Test fun hideIsDiscoverableNextToArchiveInBothConversationMenus() {
        for (screen in listOf("MainActivity", "ThreadActivity")) {
            val code = source(screen)
            val menu = code.substringAfter("items += (if (c.archived) getString(R.string.unarchive) else getString(R.string.archive))")
                .substringBefore("if (c.isGroup)")
            assertTrue(screen, menu.contains("if (!isNotes && !c.hidden) items += ConvoMenus.hideEntry(this, repo, c"))
            val hide = menu.indexOf("ConvoMenus.hideEntry(")
            val notifications = menu.indexOf("R.string.block_and_menu")
            assertTrue(screen, hide >= 0 && notifications > hide)
            assertEquals(screen == "ThreadActivity", menu.contains("onHidden = { finish() }"))
        }
        val actions = source("ConvoMenus")
        val notifications = actions.substringAfter("fun notifications(").substringBefore("fun hideEntry(")
        assertFalse(notifications.contains("R.string.hide_conversation"))
        assertEquals(1, Regex("R.string.hide_conversation").findAll(actions).count())
    }

    @Test fun sharedActionStillConfirmsAndSecuresBeforePersistingHiddenState() {
        val hide = source("ConvoMenus").substringAfter("fun hideEntry(").substringBefore("/** Whitelist")
        val confirm = hide.indexOf(".setPositiveButton(R.string.hide)")
        val secure = hide.indexOf("ConversationPrivacy.markHiding(activity)")
        val persist = hide.indexOf("repo.setConvoHidden(c.id, true)")
        val finish = hide.indexOf("onHidden()")
        assertTrue(hide.contains(".setMessage(R.string.hide_confirm)"))
        assertTrue(confirm >= 0 && secure > confirm && persist > secure && finish > persist)
        assertTrue(hide.contains(".setNegativeButton(android.R.string.cancel, null)"))
    }

    @Test fun hiddenChatsStillOpenSecurelyAndCanBeUnhiddenFromTheHiddenList() {
        val hidden = source("settings/Settings").substringAfter("class HiddenConversationsActivity")
            .substringBefore("class BlockedMessagesActivity")
        assertTrue(hidden.contains("FLAG_SECURE"))
        assertTrue(hidden.contains("repo.db.conversations().hiddenList()"))
        assertTrue(hidden.contains("R.string.unhide"))
        // Hidden list now uses the same typed route as other chat entry points.
        val open = hidden.substringAfter("0 -> com.shomer.messages.ui.ChatNavigation.open(this,")
            .substringBefore("1 -> lifecycleScope.launch")
        assertTrue(open.contains("ChatRoute(c.id, secureSource = true), keepOrigin = true)"))
        val routes = source("ChatNavigation")
        val intent = routes.substringAfter("private fun threadIntent(").substringBefore("private fun busy(")
        assertTrue(intent.contains("putExtra(ConversationPrivacy.EXTRA_SECURE_SOURCE, r.secureSource)"))
        assertTrue(intent.contains("val r = request.route"))
        val thread = source("ThreadActivity")
        val create = thread.substringAfter("override fun onCreate(").substringBefore("setContentView(binding.root)")
        assertTrue(create.contains("ConversationPrivacy(this, intent.getBooleanExtra(ConversationPrivacy.EXTRA_SECURE_SOURCE, false)"))
        val reused = thread.substringAfter("override fun onNewIntent(")
        assertTrue(reused.contains("if (route.secureSource) privacy.update(true)"))
        assertTrue(hidden.contains("repo.setConvoHidden(c.id, false)"))
    }
}
