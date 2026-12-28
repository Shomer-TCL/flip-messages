package com.shomer.messages.ui

/** Main-thread, activity-local ownership of an appearance rebuild hold.
 * Independent operations cannot release each other's hold, and a dismissal
 * callback racing activity destruction can safely release its token twice. */
internal class AppearanceDeferral(private val onReleased: () -> Unit) {
    private var count = 0
    val active: Boolean get() = count != 0

    fun acquire(): () -> Unit {
        count++
        var released = false
        return release@{
            if (released) return@release
            released = true
            check(count > 0)
            count--
            if (count == 0) onReleased()
        }
    }
}
