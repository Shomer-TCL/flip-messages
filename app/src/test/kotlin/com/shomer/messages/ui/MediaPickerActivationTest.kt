package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class MediaPickerActivationTest {
    private val key = MediaPickerKey(23, 7, 101)
    private val photo = MediaPickerCell(1, 88, false)

    @Test fun samePhysicalPressAndRenderedPhotoTogglesOnce() {
        val gate = MediaPickerActivation()
        gate.begin(key, photo)
        assertTrue(gate.finish(key, photo, false))
        assertFalse(gate.finish(key, photo, false))
    }

    @Test fun tabRefreshFocusMovementCanceledOrForeignReleaseCannotToggle() {
        val gate = MediaPickerActivation()
        for (other in listOf(null, photo.copy(video = true), photo.copy(generation = 2), photo.copy(id = 89))) {
            gate.begin(key, photo)
            assertFalse(gate.finish(key, other, false))
        }
        gate.begin(key, photo)
        assertFalse(gate.finish(key.copy(device = 8), photo, false))
        gate.begin(key, photo)
        assertFalse(gate.finish(key, photo, true))
        gate.begin(key, photo)
        gate.clear()
        assertFalse(gate.finish(key, photo, false))
    }

    @Test fun adapterClicksRequireBoundViewAndIdentityBeforeIndexing() {
        val path = "kotlin/com/shomer/messages/ui/MediaPickerDialog.kt"
        val source = listOf(File("src/main/$path"), File("app/src/main/$path")).first { it.isFile }.readText()
        val listener = source.substringAfter("grid.setOnItemClickListener")
            .substringBefore("// RIGHT soft key")
        assertTrue(source.contains("root.tag = MediaPickerCell(generation, it.id, it.video)"))
        assertTrue(source.contains("view?.tag == it"))
        assertTrue(listener.indexOf("boundCell(view, pos)") in 0 until listener.indexOf("items.getOrNull(pos)"))
        assertTrue(listener.contains("cell.id != id"))
        assertTrue(source.contains("activation.finish(edge, cell, event.isCanceled)"))
    }
}
