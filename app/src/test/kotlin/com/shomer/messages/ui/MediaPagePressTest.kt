package com.shomer.messages.ui

import com.shomer.messages.ui.MediaPagePress.Action
import org.junit.Assert.*
import org.junit.Test

class MediaPagePressTest {
    private val ok = KeypadPressIdentity(23, 3, 12)
    private val right = KeypadPressIdentity(22, 3, 12)

    @Test fun explicitMissingPartNeverFallsBackToFirst() {
        assertNull(mediaPage(listOf(12L, 8L), 7L))
        assertNull(mediaPage(emptyList(), -1))
        assertEquals(0, mediaPage(listOf(12L, 8L), -1))
        assertEquals(1, mediaPage(listOf(12L, 8L), 8L))
    }

    @Test fun matchingPressActsExactlyOnce() {
        val press = MediaPagePress()
        assertFalse(press.up(ok, 2, Action.PLAY_OR_ZOOM, canceled = false, active = true))
        assertTrue(press.down(ok, 2, Action.PLAY_OR_ZOOM, repeat = false, active = true))
        assertTrue(press.down(ok, 2, Action.PLAY_OR_ZOOM, repeat = true, active = true))
        assertTrue(press.up(ok, 2, Action.PLAY_OR_ZOOM, canceled = false, active = true))
        assertFalse(press.up(ok, 2, Action.PLAY_OR_ZOOM, canceled = false, active = true))
    }

    @Test fun canceledMismatchedOrUnfocusedReleasesDoNothing() {
        val press = MediaPagePress()
        for (release in listOf(ok.copy(device = 4), ok.copy(downTime = 123), right)) {
            press.down(ok, 2, Action.PLAY_OR_ZOOM, repeat = false, active = true)
            assertFalse(press.up(release, 2, Action.PLAY_OR_ZOOM, canceled = false, active = true))
            assertTrue(press.up(ok, 2, Action.PLAY_OR_ZOOM, canceled = false, active = true))
        }
        press.down(ok, 2, Action.PLAY_OR_ZOOM, repeat = false, active = true)
        assertFalse(press.up(ok, 2, Action.PLAY_OR_ZOOM, canceled = true, active = true))
        assertFalse(press.up(ok, 2, Action.PLAY_OR_ZOOM, canceled = false, active = true))
        press.down(ok, 2, Action.PLAY_OR_ZOOM, repeat = false, active = true)
        assertFalse(press.up(ok, 2, Action.PLAY_OR_ZOOM, canceled = false, active = false))
    }

    @Test fun aPageWindowOrModeChangeNeverTurnsAnotherPressIntoPaging() {
        val press = MediaPagePress()
        press.down(right, 2, Action.NEXT, repeat = false, active = true)
        assertFalse(press.up(right, 3, Action.NEXT, canceled = false, active = true))
        press.down(right, 2, Action.PAN, repeat = false, active = true)
        assertFalse(press.up(right, 2, Action.NEXT, canceled = false, active = true))
        press.down(right, 2, Action.NEXT, repeat = false, active = true)
        press.cancel()
        assertFalse(press.down(right, 2, Action.NEXT, repeat = true, active = true))
        assertFalse(press.up(right, 2, Action.NEXT, canceled = false, active = true))
    }

    @Test fun oldCanceledReleaseFromAnotherDeviceDoesNotStealNewPlayPress() {
        val press = MediaPagePress()
        val accessory = ok.copy(device = 7, downTime = 105)
        press.down(ok, 2, Action.PLAY_OR_ZOOM, repeat = false, active = true)
        press.down(accessory, 2, Action.PLAY_OR_ZOOM, repeat = false, active = true)
        assertFalse(press.up(ok, 2, Action.PLAY_OR_ZOOM, canceled = true, active = true))
        assertTrue(press.up(accessory, 2, Action.PLAY_OR_ZOOM, canceled = false, active = true))
        assertFalse(press.up(accessory, 2, Action.PLAY_OR_ZOOM, canceled = false, active = true))
    }
}
