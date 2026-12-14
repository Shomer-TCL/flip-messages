package com.shomer.messages.ui

/**
 * Decide which live ordinary editor may use the one shared stored draft.
 * A different simultaneous session owns its own private checkpoint. This is
 * only UI routing: send authority remains in the durable admission journal.
 */
internal class ComposeRegularEditors {
    private data class Lease(val session: String, var activities: Int)
    private val occupants = mutableMapOf<Long, Lease>()

    @Synchronized
    fun attach(generation: Long, session: String): Boolean {
        val current = occupants[generation]
        if (current == null) occupants[generation] = Lease(session, 1)
        else if (current.session != session) return false
        else current.activities++
        return true
    }

    /** Keep an already-owned generation through an off-Activity pin; never acquire an unowned one here. */
    @Synchronized
    fun retain(generation: Long, session: String): Boolean {
        val current = occupants[generation] ?: return false
        if (current.session != session) return false
        current.activities++
        return true
    }

    @Synchronized
    fun detach(generation: Long, session: String) {
        val current = occupants[generation] ?: return
        if (current.session != session) return
        if (--current.activities == 0) occupants.remove(generation)
    }
}
