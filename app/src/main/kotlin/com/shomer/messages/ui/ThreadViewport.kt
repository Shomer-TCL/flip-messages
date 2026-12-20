package com.shomer.messages.ui

/** Model the user's location separately from the message positions a refresh changes. */
internal data class ThreadViewport(
    val navigation: Long,
    val focus: Focus,
    val viewportId: Long?,
    val offset: Int,
    val atTail: Boolean
) {
    sealed interface Focus {
        data class Message(val id: Long) : Focus
        data object Reply : Focus
        data object Other : Focus
    }

    fun mayMoveViewport(now: ThreadViewport): Boolean =
        navigation == now.navigation && focus == now.focus &&
            viewportId == now.viewportId && offset == now.offset &&
            focus != Focus.Other

    fun mayFollowTail(now: ThreadViewport): Boolean =
        atTail && now.atTail && focus == Focus.Reply && mayMoveViewport(now)

    fun mayRecoverRow(now: ThreadViewport, listOwnsFocus: Boolean, hasOtherFocus: Boolean): Boolean {
        if (navigation != now.navigation || focus !is Focus.Message) return false
        return now.focus == focus ||
            (now.focus == Focus.Other && listOwnsFocus && !hasOtherFocus)
    }
}
