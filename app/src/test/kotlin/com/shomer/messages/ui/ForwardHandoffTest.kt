package com.shomer.messages.ui

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ForwardHandoffTest {
    @Test fun longEditedTextAndRecipientOwnershipRoundTripWithoutBinderFields() {
        val owner = ForwardHandoff.newToken()
        val text = "אב🙂".repeat(32_000)
        val state = ForwardHandoff.State(text, listOf(Triple("/part/fwd_exact.part", "image/png", "a.png")),
            recipients = listOf("+15550000000"), query = "working", mode = 1, start = 2, end = 4)
        val bytes = ByteArrayOutputStream().also {
            ForwardHandoff.encode(DataOutputStream(it), owner, state)
        }.toByteArray()
        assertEquals(owner to state, ForwardHandoff.decode(DataInputStream(ByteArrayInputStream(bytes))))
    }

    @Test fun oversizedTextAndMalformedFieldLengthsFailClosed() {
        val result = StringBuilder()
        ForwardHandoff.appendBody(result, " first ")
        ForwardHandoff.appendBody(result, " next ")
        assertEquals("first\n\nnext", result.toString())
        assertThrows(ForwardHandoff.TooLarge::class.java) {
            ForwardHandoff.appendBody(result, "z".repeat(ForwardHandoff.MAX_TEXT))
        }
        assertThrows(IOException::class.java) {
            val out = ByteArrayOutputStream()
            DataOutputStream(out).apply { writeInt(1); writeInt(Int.MAX_VALUE) }
            ForwardHandoff.decode(DataInputStream(ByteArrayInputStream(out.toByteArray())))
        }
    }

    @Test fun stagedAttachmentBudgetRejectsBeforeWritingAnExcessChunk() {
        val out = ByteArrayOutputStream()
        val cap = ForwardHandoff.boundedOutput(out, 4L) { IOException("over budget") }
        cap.write(0)
        cap.write(byteArrayOf(1, 2, 3))
        assertThrows(IOException::class.java) { cap.write(byteArrayOf(4, 5)) }
        assertEquals(4, out.size())
    }

    @Test fun forwardIntentAndSavedStateContainOnlyPrivateIdentifiers() {
        fun source(name: String): String {
            val root = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first { it.isDirectory }
            return File(root, "com/shomer/messages/ui/$name.kt").readText()
        }
        val thread = source("ThreadActivity").substringAfter("private fun forwardManyToNew(")
            .substringBefore("private fun toggleSelected")
        assertTrue(thread.contains(".putExtra(ForwardHandoff.EXTRA_TOKEN, token)"))
        assertFalse(thread.contains("prefill_body"))
        assertFalse(thread.contains("putStringArrayListExtra"))
        val compose = source("ComposeActivity")
        assertTrue(compose.contains("binding.bodyInput.isSaveFromParentEnabled = false"))
        assertTrue(compose.contains("outState.putString(\"forward_owner\", it)"))
        assertTrue(compose.contains("savedInstanceState?.getString(\"forward_owner\")"))
    }
}
