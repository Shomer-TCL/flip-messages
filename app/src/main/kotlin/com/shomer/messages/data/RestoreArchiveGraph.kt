package com.shomer.messages.data

import java.util.zip.ZipException

/** Validate the archive's local ID namespace before any provider writes. */
internal object RestoreArchiveGraph {
    class Changed : java.io.IOException()
    const val MAX_MESSAGES = 80_000
    val identitySections = setOf("conversations", "messages", "parts", "newDraft")
    data class Part(val owner: Long, val key: String, val declaredSize: Long)

    fun positiveId(previous: Long?, value: Long): Long {
        if (previous != null || value <= 0L) throw ZipException("invalid or repeated archive ID")
        return value
    }

    fun requiredId(id: Long?): Long = id ?: throw ZipException("missing archive ID")

    fun validate(
        conversations: Sequence<Long>, messages: Sequence<Pair<Long, Long>>, parts: Sequence<Part>,
        stagedSize: (String) -> Long?, cancelled: () -> Unit = {}
    ) {
        val chats = HashSet<Long>()
        for (chat in conversations) {
            cancelled()
            if (chat <= 0L || !chats.add(chat)) throw ZipException("invalid or duplicate conversation ID")
        }
        val msgIds = HashSet<Long>()
        for ((id, owner) in messages) {
            cancelled()
            if (id <= 0L || !msgIds.add(id) || owner !in chats) {
                throw ZipException("invalid message ID or conversation owner")
            }
        }
        val files = HashSet<String>()
        for (part in parts) {
            cancelled()
            val key = part.key
            if (part.owner !in msgIds || part.declaredSize < 0L ||
                key.isBlank() || key == "." || key == ".." ||
                key.any { it == '/' || it == '\\' || Character.isISOControl(it) } ||
                !files.add(key)) throw ZipException("invalid attachment owner or file key")
            val size = stagedSize(key) ?: throw ZipException("missing attachment file")
            // The oldest archives did not always record a size. The file
            // must still exist and be nonempty, but zero metadata is allowed.
            if (size <= 0L || part.declaredSize > 0L && size != part.declaredSize) {
                throw ZipException("incomplete attachment file")
            }
        }
    }
}
