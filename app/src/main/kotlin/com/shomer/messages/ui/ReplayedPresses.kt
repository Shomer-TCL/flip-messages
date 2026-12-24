package com.shomer.messages.ui

/**
 * The short OK presses this app sends on to the keyboard itself. They come back
 * through the same key path as the phone's own, so they must be told from those:
 * by the press's start time, and by coming from no real key device.
 */
internal class ReplayedPresses {
    private class Press(val downTime: Long, var reached: Boolean = false)
    private val presses = ArrayDeque<Press>()

    fun add(downTime: Long) {
        presses.addLast(Press(downTime))
        while (presses.size > KEPT) presses.removeFirst()
    }

    fun owns(deviceId: Int, downTime: Long) = deviceId < 0 && presses.any { it.downTime == downTime }

    /** The press came back to the message box, so nothing else needs to be done for it. */
    fun reached(downTime: Long) {
        presses.filter { it.downTime == downTime }.forEach { it.reached = true }
    }

    fun wasReached(downTime: Long) = presses.none { it.downTime == downTime && !it.reached }

    private companion object { const val KEPT = 8 }
}
