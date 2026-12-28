package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class AutoReplyScheduleEditorTest {
    private val root = if (File("src/main").exists()) File(".") else File("app")
    private val ui = root.resolve("src/main/kotlin/com/shomer/messages/ui/settings/AutoReplyUi.kt").readText()
    private val engine = root.resolve("src/main/kotlin/com/shomer/messages/util/AutoReply.kt").readText()
    private val store = root.resolve("src/main/kotlin/com/shomer/messages/util/AutoReplyScheduleStore.kt").readText()

    @Test fun actualSettingsEntryUsesSelectableRecurrenceAndOnlyMessageTextInput() {
        val settings = root.resolve("src/main/kotlin/com/shomer/messages/ui/settings/Settings.kt").readText()
        assertTrue(settings.contains("AutoReplyUi.showManager("))
        assertEquals(1, Regex("EditText\\(activity\\)").findAll(ui).count())
        assertFalse(ui.contains("parseDays("))
        assertFalse(ui.contains("parseTime("))
        assertTrue(ui.contains("setMultiChoiceItems("))
        assertTrue(ui.contains("pickDate("))
        assertTrue(ui.contains("pickMonthDay("))
        assertTrue(ui.contains("DateFormat.is24HourFormat(activity)"))
        assertTrue(ui.contains("if (!is24) steps += Step(g(R.string.sched_ampm)"))
    }

    @Test fun pickerHasVerticalFocusAndDirectionalAdjustmentAndGuardedOk() {
        val stepper = ui.substringAfter("private fun showStepper(").substringBefore("private fun pickMessage(")
        assertTrue(stepper.contains("row.nextFocusUpId"))
        assertTrue(stepper.contains("row.nextFocusDownId"))
        assertTrue(stepper.contains("rows.firstOrNull()?.requestFocus()"))
        assertTrue(stepper.contains("KeyEvent.KEYCODE_DPAD_LEFT -> false"))
        assertTrue(stepper.contains("KeyEvent.KEYCODE_DPAD_RIGHT -> true"))
        assertTrue(stepper.contains("scheduleStepperIncreases(right, row.layoutDirection == View.LAYOUT_DIRECTION_RTL)"))
        assertTrue(stepper.contains("Dpad.isOk(code)"))
        assertTrue(stepper.contains("old == press && row.hasFocus() && row.hasWindowFocus() && !event.isCanceled"))
        assertTrue(stepper.contains("if (accepted) picked() else cancelled()"))
    }

    @Test fun draftOnlyPersistsOnExplicitSaveOrConfirmedDeleteAndRejectsStaleSnapshot() {
        assertTrue(ui.contains("Field.SAVE, g(R.string.save)"))
        assertTrue(ui.contains("if (confirmed) persist(snapshot, index, null)"))
        assertTrue(ui.contains("prefs.arSchedulesJson != snapshot.raw"))
        assertTrue(store.contains("if (i != index) out.put(original.get(i))"))
        assertTrue(store.contains("entries.any { it.index == index }"))
        assertTrue(store.contains("if (!explicit)"))
        assertTrue(store.contains("require(o.optJSONArray(\"d\")?.length() == 0)"))
    }

    @Test fun schedulingRemainsAWindowForOrdinaryReplyTextNotAutomaticTimedSending() {
        assertTrue(engine.contains("val message = if (blocked) p.arBlockedMessage.trim() else"))
        assertTrue(engine.contains("override.isNotBlank() -> override"))
        assertTrue(engine.contains("active.isNotEmpty() -> active.first()"))
        assertTrue(engine.contains("parseSchedules(p).filter { it.isActive(localNow) }"))
        assertTrue(engine.contains("AutoReplyLedger.permits("))
        assertFalse(ui.contains("AlarmManager"))
        assertFalse(ui.contains("sendSms"))
    }
}
