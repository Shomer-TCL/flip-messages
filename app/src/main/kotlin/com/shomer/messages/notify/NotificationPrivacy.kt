package com.shomer.messages.notify

internal object NotificationPrivacy {
    /** [filteredOut]: left out by the whitelist / blacklist, and not a verification code let through. */
    fun eligible(hidden: Boolean, notificationBlocked: Boolean, filteredOut: Boolean = false): Boolean =
        !hidden && !notificationBlocked && !filteredOut
}
