package com.shomer.messages.notify

internal object NotificationPrivacy {
    fun eligible(hidden: Boolean, notificationBlocked: Boolean): Boolean =
        !hidden && !notificationBlocked
}
