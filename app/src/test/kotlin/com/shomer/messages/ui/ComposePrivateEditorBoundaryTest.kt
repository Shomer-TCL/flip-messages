package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ComposePrivateEditorBoundaryTest {
    @Test fun refusalDoesNotConsumeTheCheckpointAndLinkedThawCannotExposeBeforeLease() {
        val file = "kotlin/com/shomer/messages/ui/ComposeActivity.kt"
        val text = listOf(File("src/main/$file"), File("app/src/main/$file"))
            .first { it.isFile }.readText()
        val startup = text.substringAfter("override fun onCreate(")
            .substringBefore("override fun onDestroy(")
        val claim = startup.indexOf("!claimPrivateEditor(privateOwner.checkpoint)")
        val fence = startup.indexOf("admissionHeld = true", claim)
        val finish = startup.indexOf("finish()", fence)
        val load = startup.indexOf("ExternalShareSnapshot.readOwned(")
        assertTrue(claim >= 0 && fence > claim && finish > fence && load > finish)
        val linked = text.substringAfter("private fun enterLinkedDetachedEditor(")
            .substringBefore("private fun thawTransferredDraft(")
        val lease = linked.indexOf("if (!claimPrivateEditor(session)) return false")
        assertTrue(lease >= 0 && linked.indexOf("admissionSession = session") > lease)
        assertTrue(text.contains("if (!enterLinkedDetachedEditor(nextSession)) return false"))
        assertTrue(text.contains("replacement != null && enterLinkedDetachedEditor(token)"))
        val destroyed = text.substringAfter("override fun onDestroy(")
            .substringBefore("override fun onActivityResult(")
        assertTrue(destroyed.indexOf("releasePrivateEditor()") >
            destroyed.indexOf("ExternalShareSnapshot.retireResolved("))
    }
}
