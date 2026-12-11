package com.shomer.messages.ui

import org.junit.Assert.*
import org.junit.Test

class ThreadViewportTest {
    private val heldAtEdge = ThreadViewport(12L, ThreadViewport.Focus.Message(71L), 71L, 4, false)

    @Test fun heldUpAtSameEdgeDoesNotCancelPageAnchor() {
        assertTrue(heldAtEdge.mayMoveViewport(heldAtEdge.copy()))
    }

    @Test fun delayedRefreshDoesNotRestoreOlderFocusOverReplyOrNewerRow() {
        val reply = heldAtEdge.copy(focus = ThreadViewport.Focus.Reply)
        val newer = heldAtEdge.copy(focus = ThreadViewport.Focus.Message(74L))
        assertFalse(heldAtEdge.mayMoveViewport(reply))
        assertFalse(heldAtEdge.mayMoveViewport(newer))
        assertFalse(heldAtEdge.mayRecoverRow(reply, false, true))
        assertFalse(heldAtEdge.mayRecoverRow(newer, false, true))
    }

    @Test fun changingLocationOrNavigationCancelsOldOffsetRestore() {
        assertFalse(heldAtEdge.mayMoveViewport(heldAtEdge.copy(offset = 32)))
        assertFalse(heldAtEdge.mayMoveViewport(heldAtEdge.copy(navigation = 13L)))
    }

    @Test fun recycleCanOnlyReclaimTheSameLiveWindowAndNotHeaderFocus() {
        val recycling = heldAtEdge.copy(focus = ThreadViewport.Focus.Other)
        assertTrue(heldAtEdge.mayRecoverRow(recycling, true, false))
        assertFalse(heldAtEdge.mayRecoverRow(recycling, false, true))
        assertFalse(heldAtEdge.mayRecoverRow(recycling.copy(navigation = 13L), true, false))
    }

    @Test fun tailFollowingKeepsReplyCaretAndStopsIfUserScrolled() {
        val replyAtTail = heldAtEdge.copy(focus = ThreadViewport.Focus.Reply, atTail = true)
        assertTrue(replyAtTail.mayFollowTail(replyAtTail))
        assertFalse(replyAtTail.mayFollowTail(replyAtTail.copy(atTail = false)))
        assertFalse(replyAtTail.mayFollowTail(replyAtTail.copy(focus = ThreadViewport.Focus.Other)))
        assertFalse(heldAtEdge.copy(atTail = true).mayFollowTail(heldAtEdge.copy(atTail = true)))
    }
}
