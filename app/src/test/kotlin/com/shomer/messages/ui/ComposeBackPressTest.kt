package com.shomer.messages.ui

import com.shomer.messages.ui.ComposeBackPress.Action
import com.shomer.messages.ui.ComposeBackPress.Mode
import org.junit.Assert.assertEquals
import org.junit.Test

class ComposeBackPressTest {
    private val original = KeypadPressIdentity(4, 1, 100L)

    @Test fun hidingSuggestionsRetainsTheRestOfThisPressAfterTheListCollapses() {
        val back = ComposeBackPress()
        assertEquals(Action.HIDE_SUGGESTIONS, back.down(original, Mode.SUGGESTIONS, 0, true))
        assertEquals(Action.CONSUME, back.down(original, Mode.PLATFORM, 1, true))
        assertEquals(Action.CONSUME, back.up(original, Mode.PLATFORM, true))
        val next = original.copy(downTime = 200L)
        assertEquals(Action.PLATFORM, back.down(next, Mode.PLATFORM, 0, true))
        assertEquals(Action.PLATFORM, back.up(next, Mode.PLATFORM, true))
    }

    @Test fun pickerRequiresTheSameFreshPressAndSameMode() {
        val back = ComposeBackPress()
        assertEquals(Action.CONSUME, back.up(original, Mode.PICKER, true))
        assertEquals(Action.CONSUME, back.down(original, Mode.PICKER, 0, true))
        assertEquals(Action.CONSUME, back.up(original.copy(device = 2), Mode.PICKER, true))
        assertEquals(Action.EXIT_PICKER, back.up(original, Mode.PICKER, true))
        assertEquals(Action.CONSUME, back.up(original, Mode.PICKER, true))
        back.down(original, Mode.PICKER, 0, true)
        assertEquals(Action.CONSUME, back.up(original, Mode.SUGGESTIONS, true))
    }

    @Test fun canceledOrInterruptedPressCannotExitPickerOrReplay() {
        val back = ComposeBackPress()
        back.down(original, Mode.PICKER, 0, false)
        assertEquals(Action.CONSUME, back.up(original, Mode.PICKER, true))
        back.down(original, Mode.PICKER, 0, true)
        back.interrupt()
        assertEquals(Action.CONSUME, back.up(original, Mode.PICKER, true))
        back.down(original, Mode.PICKER, 0, true)
        assertEquals(Action.CONSUME, back.up(original, Mode.PICKER, false))
    }
}
