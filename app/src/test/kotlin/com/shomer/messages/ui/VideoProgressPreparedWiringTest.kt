package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoProgressPreparedWiringTest {
    private fun source(): String {
        val path = "src/main/kotlin/com/shomer/messages/ui/MediaViewerActivity.kt"
        return listOf(File(path), File("app/$path")).first { it.isFile }.readText()
    }

    @Test fun onlyMatchingPreparedVideoQueuesAnUpdatedProgressTick() {
        val src = source()
        val prepared = src.substringAfter("vv.setOnPreparedListener { mp ->")
            .substringBefore("vv.setOnCompletionListener")
        val guard = prepared.indexOf("if (!owns()) return@setOnPreparedListener")
        val tick = prepared.indexOf("startProgressTicker()")
        assertTrue(guard >= 0 && tick > guard)
        // Ownership is no longer merely a part-ID comparison: a superseded
        // player, reused holder or replacement file must not restart ticks.
        val session = src.substringAfter("val generation = ++playbackGeneration")
            .substringBefore("vv.setOnPreparedListener { mp ->")
        assertTrue(session.contains("val source = AttachmentSource.of(p)"))
        assertTrue(session.contains("activeVideoPartId = p.id"))
        assertTrue(session.contains("activeVideoView = vv"))
        val owns = session.substringAfter("fun owns(): Boolean =")
        assertTrue(owns.contains("generation == playbackGeneration && activeVideoView === vv &&"))
        assertTrue(owns.contains("currentPart()?.let { AttachmentSource.of(it) } == source"))
        assertTrue(prepared.indexOf("activeMediaPlayer = mp") > guard)
        val stop = src.substringAfter("private fun stopPlayback()").substringBefore("private fun saveCurrent(")
        val retire = stop.indexOf("++playbackGeneration")
        val clear = stop.indexOf("activeVideoView = null")
        val unlisten = stop.indexOf("vv.setOnPreparedListener(null)")
        assertTrue(retire >= 0 && clear > retire && unlisten > clear)
        assertTrue(stop.contains("progressHandler.removeCallbacks(progressTicker)"))
        val ticker = src.substringAfter("private fun startProgressTicker()").substringBefore("private fun currentVideoView")
        val remove = ticker.indexOf("removeCallbacks(progressTicker)")
        val post = ticker.indexOf("post(progressTicker)")
        assertTrue(remove >= 0 && post > remove)
    }
}
