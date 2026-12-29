package com.shomer.messages.ui

import com.shomer.messages.data.PartEntity
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class MediaWindowPolicyTest {
    private fun part(id: Long) = PartEntity(id, 9, "image/png", "/fixed/$id", "test", 10)
    @Test fun sourceIdentityRetainsMediaThroughMetadataAndDetectsActualSwap() {
        val original = part(1)
        assertEquals(AttachmentSource.of(original),
            AttachmentSource.of(original.copy(width = 20, height = 30, fileName = "renamed")))
        assertNotEquals(AttachmentSource.of(original), AttachmentSource.of(original.copy(filePath = "/new")))
        assertNotEquals(AttachmentSource.of(original), AttachmentSource.of(original.copy(size = 12)))
        assertNotEquals(AttachmentSource.of(original), AttachmentSource.of(original.copy(messageId = 10)))
    }

    @Test fun boundedWindowOrdinalAndExactSelectedId() {
        val window = MediaWindow((101L..161L).map(::part), 100, 1000)
        assertEquals(839, window.after)
        assertEquals(101, window.ordinal(0))
        assertEquals(161, window.ordinal(60))
        assertEquals(30, window.index(131))
        assertEquals(-1, window.index(99))
    }

    @Test fun viewerDoesNotRestoreFileInsideProjectionAndUsesStableSourceDiff() {
        fun source(path: String) = listOf(File(path), File("app/$path")).first { it.isFile }.readText()
        val path = "src/main/kotlin/com/shomer/messages/ui/"
        val viewer = source(path + "MediaViewerActivity.kt")
        val projection = source(path + "MediaWindow.kt")
        assertFalse(projection.contains("restoreIncomingMmsCopies"))
        assertTrue(projection.contains("newerMedia(convo, anchor.mediaDate, anchor.part.id, 30)"))
        assertTrue(projection.contains("olderMedia(convo, anchor.mediaDate, anchor.part.id, 30)"))
        assertFalse(viewer.contains("mediaForConvo(convoId)"))
        assertTrue(viewer.contains("existing.applyWindow(parts, diff)"))
        assertTrue(viewer.contains("activeVideoView === vv"))
        assertTrue(viewer.contains("override fun onViewRecycled"))
        assertTrue(viewer.contains("VisibleAttachment.load(applicationContext, repo, convoId, p, exactSource = true,"))
        assertTrue(viewer.contains("allowFiltered = filteredAuthorized"))
    }

    @Test fun filteredMediaGrantIsExactOwnerAndOneUse() {
        var now = 100L
        val grants = FilteredMediaGrants { now }
        assertFalse(grants.consume(1, "route-a", null))
        val other = grants.issue(1, "route-a")
        assertFalse(grants.consume(2, "route-a", other))
        assertFalse(grants.consume(1, "route-a", other))
        val wrongOwner = grants.issue(1, "route-a")
        assertFalse(grants.consume(1, "route-b", wrongOwner))
        val exact = grants.issue(1, "route-a")
        assertTrue(grants.consume(1, "route-a", exact))
        assertFalse(grants.consume(1, "route-a", exact))
        val old = grants.issue(1, "route-a")
        now += 15_001
        assertFalse(grants.consume(1, "route-a", old))
    }

    @Test fun explicitGalleryStatusDoesNotAutoHideOrStealFocus() {
        fun source(path: String) = listOf(File(path), File("app/$path")).first { it.isFile }.readText()
        val viewer = source("src/main/kotlin/com/shomer/messages/ui/MediaViewerActivity.kt")
        val layout = source("src/main/res/layout/activity_media.xml")
        val status = layout.substringAfter("mediaStatus").substringBefore("/>")
        assertTrue(status.contains("android:focusable=\"false\""))
        assertTrue(status.contains("android:layout_gravity=\"center\""))
        val bars = viewer.substringAfter("private fun setBars(").substringBefore("private fun scheduleHideBars")
        assertFalse(bars.contains("mediaStatus"))
        val query = viewer.substringAfter("private fun requestGallery(").substringBefore("private fun moveMedia(")
        assertTrue(query.contains("if (binding.pager.visibility != View.VISIBLE) showGalleryStatus(failed = false)"))
        assertTrue(query.contains("binding.pager.visibility = View.VISIBLE\n                    hideGalleryStatus()"))
        assertTrue(query.contains("showGalleryStatus(failed = true)"))
        assertTrue(query.contains("generation == galleryGeneration"))
        assertTrue(viewer.contains("if (!galleryFailure)"))
        assertTrue(viewer.contains("R.string.viewer_read_error"))
    }
}
