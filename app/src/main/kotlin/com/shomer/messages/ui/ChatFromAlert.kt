package com.shomer.messages.ui

import android.app.Activity
import android.content.Intent
import java.lang.ref.WeakReference

/**
 * Opens a chat from a notification (new message or reminder).
 *
 * Android puts the app's old screens back in front when a notification is opened, and starting the
 * chat plainly laid one more chat screen on top of whatever was open last time. After a few
 * notifications Back had to walk through all of them. Here the old screens are closed first, so
 * what is left is the chat list with this one chat on it: Back leaves the chat, Back again leaves
 * the app. Text typed in a closed chat is safe, it was saved as a draft when that screen paused.
 */
internal object ChatFromAlert {
    private var last: WeakReference<ThreadActivity>? = null

    fun open(from: Activity, chat: Intent) {
        chat.putExtra(ThreadActivity.EXTRA_FROM_ALERT, true)
        if (ComposeActivity.holdsUnsavedShare()) {
            // A picture or text shared from another app and not sent yet lives only in its own
            // screen. Keep that screen under the chat, and close just the chat opened this way before.
            last?.get()?.finish()
            from.startActivity(chat)
            return
        }
        val list = Intent(from, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP)
        from.startActivities(arrayOf(list, chat))
    }

    fun opened(chat: ThreadActivity) { last = WeakReference(chat) }
}
