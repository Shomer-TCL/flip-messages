package com.shomer.messages.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class QuickReplyInsertionTest {
    private fun apply(draft: String, at: Int, reply: String, maxInsert: Int = Int.MAX_VALUE): Pair<String, Int> {
        val edit = planQuickReplyInsertion(draft, at, reply)
        // A synthetic filter that only accepts the first N UTF-16 units.
        val filtered = edit.insertion.take(maxInsert)
        val final = draft.substring(0, edit.at) + filtered + draft.substring(edit.at)
        return final to edit.caretAfterInsertion(draft.length, final.length)
    }

    @Test fun insertingBeforeAWordSeparatesAndKeepsTheCaretAfterTheReply() {
        assertEquals("Please Thanks call" to 13, apply("Please call", 7, "Thanks"))
        assertEquals("Thanks call" to 6, apply("call", 0, "Thanks"))
        assertEquals("תודה היום" to 4, apply("היום", 0, "תודה"))
        assertEquals("Thanks \uD801\uDC00" to 6, apply("\uD801\uDC00", 0, "Thanks"))
    }

    @Test fun existingSpacingPunctuationAndAppendingStayIntact() {
        assertEquals("Please Thanks, call" to 13, apply("Please, call", 6, "Thanks"))
        assertEquals("Please Thanks call" to 13, apply("Please call", 6, "Thanks"))
        assertEquals("Please Thanks" to 13, apply("Please", 6, "Thanks"))
    }

    @Test fun filteredInsertionDoesNotTruncateDraftSuffixOrSkipCaretAhead() {
        assertEquals("Please Thcall" to 9, apply("Please call", 7, "Thanks", maxInsert = 2))
        assertEquals("Please call" to 7, apply("Please call", 7, "Thanks", maxInsert = 0))
    }
}
