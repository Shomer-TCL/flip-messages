package com.shomer.messages.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class ThreadDraftWiringTest {
    private fun main(path: String): File =
        listOf(File("src/main/$path"), File("app/src/main/$path")).first { it.isFile }

    @Test fun theSnapshotOwnsComposerTextCursorAndInstanceRestore() {
        val source = main("kotlin/com/shomer/messages/ui/ThreadActivity.kt").readText()
        assertTrue(source.contains("binding.composeInput.setText(stored.text)"))
        assertTrue(source.contains("binding.composeInput.setSelection(stored.start, stored.end)"))
        assertTrue(source.contains("DraftPrompt.decode(stored.attachments)"))
        assertFalse(Regex("composeInput\\.setText\\(\\s*[^)]*\\.draft\\b").containsMatchIn(source))
        val saveState = source.substringAfter("override fun onSaveInstanceState(outState: Bundle) {", "")
            .substringBefore("super.onSaveInstanceState(outState)", "")
        assertTrue("draft must save before the platform state", "saveDraft()" in saveState)

        val xml = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder().parse(main("res/layout/activity_thread.xml"))
        val edit = xml.getElementsByTagName("EditText").let { views ->
            (0 until views.length).map { views.item(it) as Element }
                .single { it.getAttribute("android:id") == "@+id/composeInput" }
        }
        assertEquals("false", edit.getAttribute("android:saveEnabled"))
    }
}
