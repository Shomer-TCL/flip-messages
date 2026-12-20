package com.shomer.messages.notify

/** A shown card is either a preview with a known source, an aggregate count,
 * or a legacy incoming alert with no stored provenance. */
internal sealed interface IncomingAlertContent {
    data class Preview(val conversation: Long, val message: Long, val related: Boolean) : IncomingAlertContent
    data object Count : IncomingAlertContent
    data object Legacy : IncomingAlertContent
}

internal data class DeletedAlertContent(val conversation: Long, val message: Long,
    val wasVisible: Boolean, val reducedUnreadCount: Boolean)

internal fun IncomingAlertContent.affectedByDeletion(deleted: DeletedAlertContent): Boolean = when (this) {
    is IncomingAlertContent.Preview -> conversation == deleted.conversation &&
        (message == deleted.message || related && deleted.wasVisible)
    IncomingAlertContent.Count -> deleted.reducedUnreadCount
    IncomingAlertContent.Legacy -> deleted.wasVisible
}
