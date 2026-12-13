package com.shomer.messages.util

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ReminderRecoveryWiringTest {
    private fun source(path: String): String =
        listOf(File("src/main/$path"), File("app/src/main/$path")).first { it.isFile }.readText()

    @Test fun receiverAndForegroundRouteThroughNonConsumingFailurePath() {
        val reminders = source("kotlin/com/shomer/messages/util/Reminders.kt")
        val main = source("kotlin/com/shomer/messages/ui/MainActivity.kt")
        val dispatch = reminders.substringAfter("fun fire(").substringBefore("data class Preview")
        val receiver = reminders.substringAfter("class ReminderReceiver").substringBefore("class ReminderOpenActivity")
        assertTrue(receiver.contains("goAsync()"))
        assertTrue(receiver.contains("Reminders.fire(app, id)"))
        assertTrue(main.substringAfter("override fun onResume()").contains("Reminders.retryOverdue(this)"))
        assertTrue(dispatch.contains("r.at > System.currentTimeMillis()"))
        assertTrue(dispatch.contains("if (!notify(context, r)) return false"))
        assertTrue(dispatch.indexOf("if (!notify") < dispatch.indexOf("save(context, list.filterNot"))
        assertTrue(reminders.contains("!compat.areNotificationsEnabled()"))
        assertTrue(reminders.contains("channel.importance == NotificationManager.IMPORTANCE_NONE"))
    }

    @Test fun genericNotificationAndFreshTargetGateDoNotUseStoredSensitiveFields() {
        val s = source("kotlin/com/shomer/messages/util/Reminders.kt")
        val notification = s.substringAfter("private fun notify(").substringBefore("class ReminderReceiver")
        val openActivity = s.substringAfter("class ReminderOpenActivity")
        assertTrue(notification.contains("R.string.remind_notification_generic_title"))
        assertTrue(notification.contains("R.string.remind_notification_generic_body"))
        assertTrue(notification.contains("ReminderOpenActivity::class.java"))
        assertTrue(openActivity.contains("Reminders.withVisibleTarget"))
        assertTrue(s.contains("convo.hidden || convo.notifBlocked"))
        assertTrue(s.contains("msg.convoId != r.convoId || msg.deletedAt != null || msg.blockedByKeyword"))
        assertFalse(s.contains("o.optString(\"title\")"))
        assertFalse(s.contains("o.optString(\"text\")"))
    }
}
