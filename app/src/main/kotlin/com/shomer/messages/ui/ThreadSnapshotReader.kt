package com.shomer.messages.ui

import com.shomer.messages.data.AppDb
import com.shomer.messages.data.ConversationEntity
import com.shomer.messages.data.MessageEntity
import com.shomer.messages.util.PhoneUtils

/** Strict DB-only window reader. Call inside Room's snapshot transaction.
 * No repository/storage mutex, file access, content resolver or UI references. */
internal object ThreadSnapshotReader {
    suspend fun read(db: AppDb, conversation: ConversationEntity,
                     input: List<MessageEntity>, deduplicate: Boolean = true): List<MessageRow> {
        val seen = HashSet<String>()
        val messages = if (!deduplicate) input else input.filter { m ->
            val id = m.telephonyId ?: return@filter true
            val fingerprint = m.providerFingerprint ?: return@filter true
            seen.add((if (m.telephonyIsMms) "m" else "s") + "$id:$fingerprint")
        }
        val ids = messages.map { it.id }
        val parts = if (ids.isEmpty()) emptyList() else db.parts().visibleByMessages(ids)
        val elements = if (ids.isEmpty()) emptyList() else db.elements().visibleByMessages(ids)
        val partsBy = parts.groupBy { it.messageId }
        val elementsBy = elements.groupBy { it.messageId }
        val names = HashMap<String, String>()
        conversation.addressList().forEachIndexed { i, address ->
            names[PhoneUtils.normalize(address)] =
                conversation.nameList().getOrNull(i)?.takeIf { it.isNotBlank() } ?: address
        }
        return messages.map { message -> MessageRow(msg = message,
            parts = partsBy[message.id].orEmpty(), elements = elementsBy[message.id].orEmpty(),
            senderName = names[PhoneUtils.normalize(message.address)] ?: message.address) }
    }
}
