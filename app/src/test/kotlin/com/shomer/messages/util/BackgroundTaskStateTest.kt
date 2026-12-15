package com.shomer.messages.util

import org.junit.Assert.*
import org.junit.Test

class BackgroundTaskStateTest {
    private class Ui {
        val queued = ArrayDeque<() -> Unit>()
        val fallback = mutableListOf<Pair<String, BackgroundTaskState.Result>>()
        val state = BackgroundTaskState<String>({ queued.addLast(it) }) { context, result ->
            fallback += context to result
        }
        fun drain() {
            while (queued.isNotEmpty()) queued.removeFirst()()
        }
        fun start(name: String, cancellable: Boolean = true) =
            state.start(name, 1, 2, 3, cancellable)!!
    }

    @Test fun queuedCompletionIsImmutableAndOldDismissalDoesNotDetachNewRun() {
        val ui = Ui()
        val old = ui.start("restore")
        var oldResult: Pair<BackgroundTaskState.Result, Boolean>? = null
        var newResult: Pair<BackgroundTaskState.Result, Boolean>? = null
        val newProgress = mutableListOf<BackgroundTaskState.Progress>()
        lateinit var oldListener: BackgroundTaskState.Attachment
        oldListener = ui.state.attach(old, { fail("Finished task must not post old progress") },
            { result, superseded ->
                oldResult = result to superseded
                ui.state.detach(old, oldListener)
            }, {})!!
        old.report(10, "old progress")
        old.finish(false, "old error", settingsApplied = true, cancelled = true)

        val new = ui.start("export")
        ui.state.attach(new, { newProgress += it },
            { result, superseded -> newResult = result to superseded }, {})
        new.report(42, "new progress")
        assertFalse(old.cancel())
        old.disallowCancel()
        old.report(33, "ignored")
        old.finish(true, "ignored")
        ui.drain()

        assertEquals(BackgroundTaskState.Result(false, "old error", true, true, 3) to true, oldResult)
        assertTrue(new.cancellable)
        assertFalse(new.cancelRequested)
        assertNull(newResult)
        assertEquals(BackgroundTaskState.Progress(42, "new progress"), newProgress.last())
        new.finish(true, "new file")
        ui.drain()
        assertEquals(BackgroundTaskState.Result(true, "new file", false, false, 2) to false, newResult)
        assertTrue(ui.fallback.isEmpty())
    }

    @Test fun reattachmentUsesLiveProgressAndOldDismissOnlyDetachesItsOwnListener() {
        val ui = Ui()
        val run = ui.start("backup")
        val updates = mutableListOf<BackgroundTaskState.Progress>()
        var replaced = false
        lateinit var old: BackgroundTaskState.Attachment
        old = ui.state.attach(run, { fail("Old window got an update") }, { _, _ -> fail() },
            { replaced = true; ui.state.detach(run, old) })!!
        run.report(25, "copying")
        ui.state.attach(run, { updates += it }, { _, _ -> }, { fail() })
        ui.drain()
        assertTrue(replaced)
        assertEquals(listOf(BackgroundTaskState.Progress(25, "copying")), updates)
        run.report(50, null)
        ui.drain()
        assertEquals(BackgroundTaskState.Progress(50, "copying"), updates.last())
    }

    @Test fun finishBeforeAttachCannotAdoptNextRunAndFallsBackToOriginalContext() {
        val ui = Ui()
        val ended = ui.start("original")
        ended.finish(false, "not saved")
        ui.start("next")
        assertNull(ui.state.attach(ended, { fail() }, { _, _ -> fail() }, { fail() }))
        ui.drain()
        assertEquals(listOf("original" to BackgroundTaskState.Result(false, "not saved", false, false, 3)),
            ui.fallback)
    }

    @Test fun cancelAndClosePublishEvenWithoutNewByteProgress() {
        val ui = Ui()
        val run = ui.start("restore")
        val actionStates = mutableListOf<Pair<Boolean, Boolean>>()
        ui.state.attach(run, { actionStates += run.cancellable to run.cancelRequested },
            { _, _ -> fail("task is still running") }, { fail("same window") })
        ui.drain()
        assertTrue(run.cancel())
        ui.drain()
        run.disallowCancel()
        ui.drain()
        assertEquals(listOf(true to false, true to true, false to true), actionStates)
        assertFalse(run.cancel())
    }

    @Test fun detachWhileCompletionIsQueuedSuppressesDialogButNotItsResult() {
        val ui = Ui()
        val run = ui.start("backup")
        val listener = ui.state.attach(run, { fail() }, { _, _ -> fail() }, { fail() })!!
        assertTrue(run.cancel())
        run.finish(false, "cancelled", cancelled = true)
        ui.state.detach(run, listener)
        ui.drain()
        assertEquals(listOf("backup" to BackgroundTaskState.Result(false, "cancelled", false, true, 3)),
            ui.fallback)
    }
}
