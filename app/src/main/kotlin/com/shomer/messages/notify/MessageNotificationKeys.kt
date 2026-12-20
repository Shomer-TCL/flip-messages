package com.shomer.messages.notify

/** Android identifies a notification by (tag, id), not by id alone. */
internal data class MessageNotificationKey(val tag: String, val id: Int)

internal object MessageNotificationKeys {
    private const val THREAD_PREFIX = "messages.incoming."
    val summary = MessageNotificationKey("messages.summary", 1000)
    val role = MessageNotificationKey("messages.default-role", 1001)

    // The full Long stays in the tag even if two IDs have the same low bits.
    fun thread(chatId: Long) = MessageNotificationKey(THREAD_PREFIX + chatId, chatId.toInt())
    fun reminder(reminderId: Long) =
        MessageNotificationKey("messages.reminder." + reminderId, reminderId.toInt())

    fun isIncoming(tag: String?): Boolean =
        tag == summary.tag || tag?.startsWith(THREAD_PREFIX) == true
}
