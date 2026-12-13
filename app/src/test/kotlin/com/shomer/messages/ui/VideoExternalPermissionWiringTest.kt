package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoExternalPermissionWiringTest {
    @Test fun decoderFailureNeverSharesTheFile() {
        val path = "src/main/kotlin/com/shomer/messages/ui/MediaViewerActivity.kt"
        val source = listOf(File(path), File("app/$path")).first { it.isFile }.readText()
        val playback = source.substringAfter("private fun playVisible(").substringBefore("private fun seekBy(")
        assertTrue("showInAppVideoFailure()" in playback)
        assertFalse("openWithSystemPlayer(" in playback)
        assertFalse("FLAG_GRANT_READ_URI_PERMISSION" in playback)
        val external = source.substringAfter("private fun openWithSystemPlayer(")
        assertTrue("visibleFile(candidate)" in external)
        assertTrue("Intent.createChooser(view" in external)
    }
}
