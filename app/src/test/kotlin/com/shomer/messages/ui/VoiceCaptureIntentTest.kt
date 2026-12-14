package com.shomer.messages.ui

import org.junit.Assert.*
import org.junit.Test

class VoiceCaptureIntentTest {
    @Test fun releaseBeforeNativeStartNeverKeepsTheTake() {
        val take = VoiceCaptureIntent()
        assertTrue(take.mayOpen())
        take.requestSeal()
        assertFalse(take.mayOpen())
        assertFalse(take.didStart())
        assertEquals(VoiceCaptureIntent.Completion.DROP, take.finish())
    }

    @Test fun matchingReleaseCanSealLiveCapture() {
        val take = VoiceCaptureIntent()
        assertTrue(take.didStart())
        take.requestSeal()
        assertEquals(VoiceCaptureIntent.Completion.KEEP, take.finish())
        assertFalse(take.interrupt())
    }

    @Test fun cancellationOverridesAReleaseAndAStagedResult() {
        val take = VoiceCaptureIntent()
        assertTrue(take.didStart())
        take.requestSeal()
        take.discard()
        assertEquals(VoiceCaptureIntent.Completion.DROP, take.finish())

        val completed = VoiceCaptureIntent()
        assertTrue(completed.didStart())
        assertEquals(VoiceCaptureIntent.Completion.KEEP, completed.finish())
        completed.discard()
        assertTrue(completed.discarded())
    }

    @Test fun focusLossBeforeOrAfterStartPreventsAttachment() {
        val opening = VoiceCaptureIntent()
        assertTrue(opening.interrupt())
        assertFalse(opening.mayOpen())
        assertFalse(opening.didStart())
        assertEquals(VoiceCaptureIntent.Completion.INTERRUPTED, opening.finish())

        val closing = VoiceCaptureIntent()
        assertTrue(closing.didStart())
        closing.requestSeal()
        assertTrue(closing.interrupt())
        assertEquals(VoiceCaptureIntent.Completion.INTERRUPTED, closing.finish())
    }
}
