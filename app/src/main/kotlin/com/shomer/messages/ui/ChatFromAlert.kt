package com.shomer.messages.ui

import android.app.Activity
import android.content.Intent

/** Notifications and reminders use the very same private chat route as the inbox. */
internal object ChatFromAlert {
    fun open(from: Activity, chat: Intent): Boolean =
        ChatNavigation.open(from, ChatNavigation.fromIntent(chat))
}
