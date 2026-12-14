package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickReplyInsertionTest {
    @Test fun insertingBeforeAWordSeparatesAndKeepsTheCaretAfterTheReply() {
        assertEquals(QuickReplyDraft("Please Thanks call", 13), quickReplyInsertion("Please call", 7, "Thanks"))
        assertEquals(QuickReplyDraft("Thanks call", 6), quickReplyInsertion("call", 0, "Thanks"))
        assertEquals(QuickReplyDraft("תודה היום", 4), quickReplyInsertion("היום", 0, "תודה"))
        assertEquals(QuickReplyDraft("Thanks \uD801\uDC00", 6), quickReplyInsertion("\uD801\uDC00", 0, "Thanks"))
    }

    @Test fun existingSpacingPunctuationAndAppendingStayIntact() {
        assertEquals(QuickReplyDraft("Please Thanks, call", 13), quickReplyInsertion("Please, call", 6, "Thanks"))
        assertEquals(QuickReplyDraft("Please Thanks call", 13), quickReplyInsertion("Please call", 6, "Thanks"))
        assertEquals(QuickReplyDraft("Please Thanks", 13), quickReplyInsertion("Please", 6, "Thanks"))
    }

    @Test fun androidDraftInsertionUsesTheTestedTextAndCaret() {
        val path = "src/main/kotlin/com/shomer/messages/ui/QuickReplies.kt"
        val source = listOf(File(path), File("app/$path")).first { it.isFile }.readText()
        val insert = source.substringAfter("fun insert(field: EditText, text: String)")
        assertTrue(insert.contains("quickReplyInsertion(cur, field.selectionEnd, text)"))
        assertTrue(insert.contains("field.setText(inserted.text)"))
        assertTrue(insert.contains("field.setSelection(inserted.caret)"))
    }
}
