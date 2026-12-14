package com.shomer.messages.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class InboxScheduleAndViewportWiringTest {
    private fun source(file: String): String {
        val root = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first { it.isDirectory }
        return File(root, "com/shomer/messages/$file").readText()
    }

    @Test fun scheduleCancellationOrFailureReturnsToEditorWithoutDiscarding() {
        val inbox = source("ui/MainActivity.kt")
        val picker = source("ui/ScheduleTimePicker.kt")
        val draft = source("ui/InboxScheduleDraft.kt")
        assertTrue(inbox.contains("ScheduleTimePicker.show(this, onCancelled = {"))
        assertTrue(inbox.contains("inboxSchedule.retryEditing()"))
        assertTrue(draft.contains("if (queued) text = \"\""))
        assertTrue(draft.contains("if (previous.stage != Stage.EDITING || text.isBlank()) return"))
        assertTrue(picker.split("if (!advanced) onCancelled?.invoke()").size == 3)
    }

    @Test fun exactAlarmGrantDoesNotSendOverdueSms() {
        val receiver = source("sms/Receivers.kt")
        val repo = source("data/Repo.kt")
        val grant = receiver.substringAfter("ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED")
            .substringBefore("Intent.ACTION_BOOT_COMPLETED")
        assertTrue(grant.contains("AlarmTiming.isExactAvailable(context)"))
        assertTrue(grant.contains("repo.rescheduleFutureAlarms()"))
        val entry = repo.substringAfter("internal suspend fun rescheduleFutureAlarms()")
            .substringBefore("private suspend fun rearmSchedules")
        assertTrue(entry.contains("rearmSchedules(futureOnly = true)"))
        assertTrue(!entry.contains("fireScheduled"))
        val rearm = repo.substringAfter("private suspend fun rearmSchedules")
            .substringBefore("enum class ScheduleAlarmRetry")
        assertTrue(rearm.contains("if (!futureOnly) fireScheduled(m.id)"))
        assertTrue(rearm.contains("rearmPendingAlarm(m.id, at, strictlyFuture = futureOnly)"))
        assertTrue(rearm.split("fireScheduled(").size == 2)
        val registerOnly = rearm.substringAfter("private suspend fun rearmPendingAlarm(")
        assertTrue(registerOnly.contains("(strictlyFuture && at <= System.currentTimeMillis())"))
        assertTrue(registerOnly.contains("setAlarm(messageId, at)"))
        assertTrue(!registerOnly.contains("fireScheduled"))
    }

    @Test fun statePrefersExactVisibleThreadAnchorOverOldLaunchIntent() {
        val thread = source("ui/ThreadActivity.kt")
        val startup = thread.substringAfter("val saved = pendingRestoredViewport").substringBefore("scheduleMarkRead()")
        assertTrue(startup.indexOf("restoreViewport(saved)") in 0 until startup.indexOf("loadAround(target"))
        val restore = thread.substringAfter("private fun restoreViewport").substringBefore("private fun loadAround")
        assertTrue(restore.contains("dao.visibleById(convoId, saved.id)"))
        assertTrue(restore.contains("if (restoredId == saved.id) saved.offset else 0"))
        assertTrue(restore.contains("findViewHolderForItemId(restoredId"))
        assertTrue(restore.contains("viewportNavigation != startNavigation"))
    }
}
