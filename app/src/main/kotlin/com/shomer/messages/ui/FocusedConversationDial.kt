package com.shomer.messages.ui

import com.shomer.messages.data.ConversationEntity
import com.shomer.messages.data.NotesChat

/** A physical Call key must use the rendered row, if it still agrees with the visible list. */
internal fun focusedConversationDialAddress(
    bound: ConversationEntity?, current: ConversationEntity?,
): String? {
    if (bound == null || current == null || bound.id != current.id || bound.convoKey != current.convoKey ||
        bound.hidden || current.hidden || bound.isGroup || current.isGroup || NotesChat.isNotes(current)) return null
    val lastShown = bound.addressList().singleOrNull()?.trim() ?: return null
    val address = current.addressList().singleOrNull()?.trim() ?: return null
    if (address != lastShown || address.none { it in '0'..'9' }) return null
    // Imported MMS/email sender labels and unresolved "Unknown" are not dial strings.
    return address.takeIf { value -> value.all { it in '0'..'9' || it in "+ .()-*#" } }
}
