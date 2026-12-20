package com.shomer.messages.data

/** A backup is history, not permission to send on this installation. */
internal object RestoreSchedulePolicy {
    fun keepsLocal(status: Int, scheduledAt: Long?): Boolean =
        scheduledAt != null || when (status) {
            MsgStatus.SCHEDULED, MsgStatus.SCHEDULE_MISSED, MsgStatus.SCHEDULE_ALARM_FAILED, MsgStatus.CANCELED, MsgStatus.RETRYING,
            MsgStatus.SENDING, MsgStatus.COMPRESSING -> true
            else -> false
        }

    fun paused(message: MessageEntity, conversationId: Long): MessageEntity = message.copy(
        id = 0, convoId = conversationId, isMine = true, read = true, status = MsgStatus.CANCELED,
        scheduledAt = null, blockedByKeyword = false, deletedAt = null,
        recipientStatuses = "", deliveryDebug = "", telephonyId = null,
        telephonyIsMms = false
    )
}
