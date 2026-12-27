package com.shomer.messages.ui

import com.shomer.messages.data.ConversationEntity
import com.shomer.messages.data.SearchTitle
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class LiveSearchPolicyTest {
    @Test fun coarseTitleQueryDoesNotDiscardUnicodeOrCrossParticipantMatches() {
        assertEquals("Alice Smith", SearchScope.coarseTitleQuery("Alice Smith"))
        assertEquals("123", SearchScope.coarseTitleQuery("123"))
        assertEquals("", SearchScope.coarseTitleQuery("Alice, Bob"))
        assertEquals("", SearchScope.coarseTitleQuery("שולם"))
        assertEquals("", SearchScope.coarseTitleQuery("İstanbul"))
        assertEquals("", SearchScope.coarseTitleQuery("A\nB"))
        assertTrue(SearchScope.LIVE_DEBOUNCE_MS in 180L..250L)
    }

    @Test fun nameAndNumberSearchUseTheSameVisibleConversationTitle() {
        val group = SearchTitle(42, "+1555123|+1555987", "Alice|", "")
        val conversation = ConversationEntity(id = group.id, convoKey = "example",
            addresses = group.addresses, cachedNames = group.cachedNames, customName = group.customName)
        assertEquals(conversation.displayTitle(), group.displayTitle())
        assertTrue(group.matches("alice, +1555"))
        assertTrue(group.matches("555123"))
        assertEquals("Alice, +1555987 (+1555123)", group.resultTitle("555123"))
        assertFalse(group.matches("unknown"))
        val renamed = group.copy(customName = "Kate")
        assertTrue(renamed.matches("kate"))
        assertEquals("Kate", renamed.resultTitle("kate"))
        assertTrue(renamed.matches("555987"))
    }

    @Test fun sourceCancelsImmediatelyAndDebouncesOnlyTextEdits() {
        val root = if (File("src/main").exists()) File(".") else File("app")
        val source = root.resolve("src/main/kotlin/com/shomer/messages/ui/SearchActivity.kt").readText()
        val watcher = source.substringAfter("binding.searchInput.doAfterTextChanged")
            .substringBefore("if (savedInstanceState == null)")
        assertTrue(watcher.contains("run(text, live = true)"))
        val runner = source.substringAfter("private fun run(query: String")
            .substringBefore("override fun onStop()")
        assertTrue(runner.indexOf("clearResults(keepRestore)") in 0 until runner.indexOf("delay(SearchScope.LIVE_DEBOUNCE_MS)"))
        assertTrue(runner.contains("if (!requests.isCurrent(generation)) return@launch"))
        assertTrue(runner.contains("binding.searchInput.text?.toString()?.trim() != term"))
        assertTrue(runner.contains("!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)"))
        assertTrue(runner.contains("messages.searchCodes(term, hiddenOnly, notesEnabled, NotesChat.KEY)"))
        assertTrue(runner.contains("searchTitlePage("))
        assertTrue(runner.contains("searchTitlePreviews("))
        assertFalse(runner.contains("conversations().all()"))
        assertFalse(runner.contains("messages().newest("))
        assertTrue(source.substringAfter("private fun refreshVisibleResults()")
            .substringBefore("private fun restoreResultFocusIfReady()").contains("if (debouncing) return"))
        assertTrue(source.substringAfter("private fun clearResults")
            .substringBefore("private fun searchLimitMessage").contains("requests.invalidate()"))
    }

    @Test fun titlePreviewAndOpenRecheckAreCodeOnlyForUnlistedChats() {
        val root = if (File("src/main").exists()) File(".") else File("app")
        val db = root.resolve("src/main/kotlin/com/shomer/messages/data/Db.kt").readText()
        val title = db.substringAfter("/** The newest search-visible preview").substringBefore("searchTitlePreviews")
        val reopen = db.substringAfter("/** Recheck the exact message under the same search scope").substringBefore("searchVisibleById")
        for (query in listOf(title, reopen)) {
            assertTrue(query.contains("CASE WHEN c.walled = 1 THEN m.filterCode ELSE m.body END AS body"))
            assertTrue(query.contains("c.filtered = 0"))
            assertTrue(query.contains("filterPass = 1"))
            assertTrue(query.contains("filterCode != ''"))
            assertTrue(query.contains("c.hidden = :hidden"))
        }
    }
}
