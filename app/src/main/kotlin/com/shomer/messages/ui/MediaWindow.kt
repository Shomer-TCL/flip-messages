package com.shomer.messages.ui

import androidx.room.withTransaction
import com.shomer.messages.data.PartEntity
import com.shomer.messages.data.Repo

internal data class MediaWindow(val parts: List<PartEntity>, val before: Int, val total: Int) {
    val after: Int get() = (total - before - parts.size).coerceAtLeast(0)
    fun ordinal(index: Int) = before + index + 1
    fun index(id: Long) = parts.indexOfFirst { it.id == id }
}

/** Bounded projection only. No attachment storage/provider recovery in Room. */
internal suspend fun Repo.mediaWindow(convo: Long, wanted: Long,
                                      allowFiltered: Boolean = false): MediaWindow? = db.withTransaction {
    val c = db.conversations().byId(convo) ?: return@withTransaction null
    if (c.walled || c.filtered && !allowFiltered) return@withTransaction null
    val dao = db.parts()
    val anchor = if (wanted > 0) dao.mediaAnchor(convo, wanted) else dao.latestMedia(convo)
    if (anchor == null) return@withTransaction null
    val newer = dao.newerMedia(convo, anchor.mediaDate, anchor.part.id, 30).asReversed()
    val older = dao.olderMedia(convo, anchor.mediaDate, anchor.part.id, 30)
    val before = dao.countNewerMedia(convo, anchor.mediaDate, anchor.part.id) - newer.size
    MediaWindow((newer + anchor + older).map { it.part }, before.coerceAtLeast(0), dao.mediaCount(convo))
}
