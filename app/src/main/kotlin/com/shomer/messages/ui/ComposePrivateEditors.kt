package com.shomer.messages.ui

/** A private checkpoint can be editable in only one Activity instance. */
internal class ComposePrivateEditors {
    private val holders = mutableMapOf<String, Any>()

    @Synchronized
    fun claim(checkpoint: String, instance: Any): Boolean {
        val current = holders[checkpoint]
        if (current != null && current !== instance) return false
        holders[checkpoint] = instance
        return true
    }

    @Synchronized
    fun owns(checkpoint: String, instance: Any): Boolean = holders[checkpoint] === instance

    @Synchronized
    fun release(checkpoint: String, instance: Any) {
        if (holders[checkpoint] === instance) holders.remove(checkpoint)
    }
}
