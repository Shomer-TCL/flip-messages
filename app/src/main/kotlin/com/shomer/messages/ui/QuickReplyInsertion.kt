package com.shomer.messages.ui

internal data class QuickReplyEdit(val at: Int, val insertion: String, val replyEnd: Int) {
    fun caretAfterInsertion(oldLength: Int, newLength: Int): Int {
        val accepted = (newLength - oldLength).coerceIn(0, replyEnd)
        return (at + accepted).coerceIn(0, newLength)
    }
}

internal fun planQuickReplyInsertion(draft: CharSequence, selectionEnd: Int, reply: String): QuickReplyEdit {
    val at = selectionEnd.coerceIn(0, draft.length)
    val prefix = if (at == 0 || draft[at - 1] == ' ' || draft[at - 1] == '\n') "" else " "
    val phrase = prefix + reply
    val separator = if (reply.lastOrNull()?.isWhitespace() == false &&
        at < draft.length && Character.isLetterOrDigit(Character.codePointAt(draft, at))
    ) " " else ""
    return QuickReplyEdit(at, phrase + separator, phrase.length)
}
