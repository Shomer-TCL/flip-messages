package com.shomer.messages.ui

import com.shomer.messages.data.MmsContentPolicy
import com.shomer.messages.data.PartEntity

/** A narrow payload is valid only if the old bubble can keep every non-meta view. */
internal fun messageRowMetaOnly(old: MessageRow, next: MessageRow): Boolean {
    if (old.isSystemLine || next.isSystemLine || old == next) return false
    val message = old.msg
    val updated = next.msg
    // Empty MMS bubbles use status to distinguish failed from unavailable.
    if (message.status != updated.status &&
        MmsContentPolicy.emptyContent(message.isMms, message.body, old.parts.size)) return false
    return old.copy(msg = message.copy(
        status = updated.status,
        date = updated.date,
        scheduledAt = updated.scheduledAt,
        recipientStatuses = updated.recipientStatuses,
        read = updated.read,
        dispatchToken = updated.dispatchToken,
        deliveryDebug = updated.deliveryDebug,
        elementsExtracted = updated.elementsExtracted,
        incomingNoticeClaimed = updated.incomingNoticeClaimed
    )) == next
}

/** A repair can replace the local copy without changing the database part ID. */
internal data class ThumbnailSource(val id: Long, val messageId: Long, val path: String, val size: Long, val mime: String) {
    companion object {
        fun of(part: PartEntity) = ThumbnailSource(
            part.id, part.messageId, part.filePath, part.size, part.mimeType
        )
    }
}

/** Small, adapter-local cache: no old file's aspect ratio can size its replacement. */
internal class ThumbnailSizes(private val maximum: Int = 512) {
    private val sizes = LinkedHashMap<ThumbnailSource, Pair<Int, Int>>(16, .75f, true)

    operator fun get(source: ThumbnailSource): Pair<Int, Int>? = sizes[source]

    fun remember(source: ThumbnailSource, dimensions: Pair<Int, Int>): Boolean {
        if (dimensions.first <= 0 || dimensions.second <= 0 || sizes[source] != null) return false
        sizes[source] = dimensions
        if (sizes.size > maximum.coerceAtLeast(1)) sizes.remove(sizes.keys.first())
        return true
    }
}
