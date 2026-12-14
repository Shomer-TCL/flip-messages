package com.shomer.messages.ui

internal data class QuickReplyDraft(val text: String, val caret: Int)

internal fun quickReplyInsertion(draft: String, selectionEnd: Int, reply: String): QuickReplyDraft {
    val at = selectionEnd.coerceIn(0, draft.length)
    val before = draft.substring(0, at)
    val after = draft.substring(at)
    val prefix = if (before.isEmpty() || before.endsWith(" ") || before.endsWith("\n")) "" else " "
    val head = before + prefix + reply
    val separator = if (reply.lastOrNull()?.isWhitespace() == false &&
        after.isNotEmpty() && Character.isLetterOrDigit(after.codePointAt(0))
    ) " " else ""
    return QuickReplyDraft(head + separator + after, head.length)
}
