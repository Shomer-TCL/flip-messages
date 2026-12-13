package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class AudioPlaybackPolicyTest {
    @Test fun replacingOrClosingAPlayerInvalidatesItsCallbacks() {
        val state = AudioGeneration()
        assertNull(state.current())
        val first = state.next()!!
        assertTrue(state.owns(first))
        val second = state.next()!!
        assertFalse(state.owns(first))
        assertEquals(second, state.current())
        assertTrue(state.close())
        assertFalse(state.owns(second))
        assertNull(state.next())
        assertFalse(state.close())
    }

    @Test fun relativeSeeksCanAccumulateBeforeDurationIsKnown() {
        val seek = AudioPosition(4_000)
        seek.shift(5_000)
        seek.shift(5_000)
        assertEquals(14_000, seek.target(20_000))
        assertEquals(7_000, seek.target(7_000))
        seek.shift(-15_000)
        assertEquals(0, seek.target(30_000))
        seek.shift(Int.MAX_VALUE)
        seek.shift(Int.MAX_VALUE)
        assertEquals(60_000, seek.target(60_000))
    }

    @Test fun nativeSetupAndReleaseAreNotDialogOperations() {
        fun source(name: String) = listOf(File("src/main"), File("app/src/main"))
            .map { it.resolve("kotlin/com/shomer/messages/ui/$name.kt") }.first { it.isFile }.readText()
        val dialog = source("AudioPlayerDialog")
        val player = source("AudioPlaybackSession")
        assertFalse(dialog.contains("MediaPlayer()"))
        assertFalse(player.contains(".prepare()"))
        assertTrue(player.indexOf("player = mp") in 0 until player.indexOf("mp.setAudioAttributes"))
        assertTrue(player.contains("mp.prepareAsync()"))
        assertTrue(player.contains("player === mp"))
        assertTrue(dialog.contains("session.close { focus.end() }"))
    }
}
