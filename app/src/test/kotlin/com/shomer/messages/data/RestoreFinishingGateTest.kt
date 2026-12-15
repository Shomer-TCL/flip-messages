package com.shomer.messages.data

import com.shomer.messages.util.BackgroundTaskState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoreFinishingGateTest {
    private val state = BackgroundTaskState<String>({}, { _, _ -> })

    @Test fun cancelQueuedImmediatelyBeforeClosingLaneIsHonored() {
        val run = state.start("test", 1, 2, 3, cancellable = true)!!
        assertFalse(run.cancelRequested) // the earlier check at the old call site
        assertFalse(beginRestoreFinishing({
            assertTrue(run.cancel()) // user wins before the synchronized barrier
            run.disallowCancel()
        }, { run.cancelRequested }))
    }

    @Test fun cancelAfterClosingLaneCannotInterruptFinishing() {
        val run = state.start("test", 1, 2, 3, cancellable = true)!!
        assertTrue(beginRestoreFinishing({
            run.disallowCancel() // worker wins before the UI request
            assertFalse(run.cancel())
        }, { run.cancelRequested }))
        assertFalse(run.cancellable)
        assertFalse(run.cancelRequested)
    }
}
