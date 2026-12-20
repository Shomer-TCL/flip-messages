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
        val guard = prepared.indexOf("currentPart()?.id != p.id) return@setOnPreparedListener")
        val tick = prepared.indexOf("startProgressTicker()")
        assertTrue(guard >= 0 && tick > guard)
        assertTrue(prepared.contains("activeVideoPartId != p.id"))
        val ticker = src.substringAfter("private fun startProgressTicker()").substringBefore("private fun currentVideoView")
        val remove = ticker.indexOf("removeCallbacks(progressTicker)")
        val post = ticker.indexOf("post(progressTicker)")
        assertTrue(remove >= 0 && post > remove)
    }
}
