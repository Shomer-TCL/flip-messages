package com.shomer.messages.util

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ReminderRegistrationWiringTest {
    private fun source(path: String) = listOf(File("src/main/$path"), File("app/src/main/$path"))
        .first { it.isFile }.readText()

    @Test fun addCommitsAVisiblePendingEntryBeforeTryingThePhoneAlarm() {
        val repo = source("kotlin/com/shomer/messages/util/Reminders.kt")
        val add = repo.substringAfter("suspend fun add(").substringBefore("suspend fun cancel(")
        val register = repo.substringAfter("private fun register(").substringBefore("suspend fun fire(")
        assertTrue(add.contains("registrationPending = true"))
        assertTrue(add.indexOf("if (!save(context, list + reminder))") in 0 until add.indexOf("register(context, reminder)"))
        assertTrue(repo.contains(".putString(KEY, arr.toString()).commit()"))
        assertTrue(register.indexOf("setAlarm(context, r, at)") in 0 until register.lastIndexOf("registrationPending = false"))
        assertTrue(add.contains("SaveResult.SCHEDULED else SaveResult.PENDING"))
        assertTrue(repo.contains("optBoolean(\"registrationPending\", false)"))
    }

    @Test fun onlyConfirmedRegistrationIsLabelledScheduledAndPendingAllowsExplicitRetry() {
        val ui = source("kotlin/com/shomer/messages/ui/RemindMe.kt")
        assertTrue(ui.contains("Reminders.SaveResult.SCHEDULED ->"))
        assertTrue(ui.contains("Reminders.SaveResult.PENDING -> activity.getString(R.string.remind_saved_registration_pending)"))
        assertTrue(ui.contains("Reminders.retryRegistration(activity, r.id)"))
        assertTrue(ui.contains("Reminders.SaveResult.STORAGE_UNCONFIRMED ->"))
        assertTrue(ui.contains("if (cancelled) R.string.remind_cancelled"))
    }
}
