package com.shomer.messages.ui

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ExternalSharePrivacyTest {
    private val token = "a".repeat(32)
    private val other = "b".repeat(32)
    private fun encode(state: ExternalShareSnapshot.State) = ByteArrayOutputStream().also {
        ExternalShareSnapshot.encode(DataOutputStream(it), token, state)
    }.toByteArray()
    private fun decode(bytes: ByteArray, owner: String = token) =
        ExternalShareSnapshot.decode(DataInputStream(ByteArrayInputStream(bytes)), owner)

    @Test fun largeEditorAndStagingRoundTripOffBundle() {
        val body = "ה".repeat(ForwardHandoff.MAX_TEXT)
        val editor = ForwardHandoff.State(body, listOf(Triple("owned", "image/png", "test.png")),
            listOf("+15555550123"), "a", 1, 22, 27)
        val s = ExternalShareSnapshot.State(editor, setOf("b".repeat(64)), finished = false, needsTarget = true)
        val bytes = encode(s)
        assertTrue(bytes.size > 300_000)
        assertEquals(s, decode(bytes))
    }

    @Test fun wrongOwnerTruncationAndOversizeAreRejected() {
        val s = ExternalShareSnapshot.State(ForwardHandoff.State("Hi", emptyList()), emptySet(), true, false)
        val bytes = encode(s)
        assertThrows(IOException::class.java) { decode(bytes, other) }
        assertThrows(IOException::class.java) { decode(bytes.copyOf(bytes.size - 1)) }
        assertThrows(ForwardHandoff.TooLarge::class.java) {
            encode(s.copy(editor = s.editor.copy(text = "x".repeat(ForwardHandoff.MAX_TEXT + 1))))
        }
        assertThrows(IllegalArgumentException::class.java) { encode(s.copy(handled = setOf("content://private"))) }
    }

    @Test fun privacyDefaultsClosedAndNeverUnpinsRenderedPrivateContent() {
        val a = ConversationPrivacyPolicy()
        assertTrue(a.secure(null))
        assertFalse(a.pinned)
        assertFalse(a.secure(false))
        assertTrue(a.secure(null))
        assertTrue(a.secure(true))
        assertTrue(a.secure(false))
        assertTrue(a.pinned)
        val descendant = ConversationPrivacyPolicy(true)
        assertTrue(descendant.secure(false))
        assertTrue(descendant.pinned)
    }
}
