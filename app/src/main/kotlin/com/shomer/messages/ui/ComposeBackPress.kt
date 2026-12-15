package com.shomer.messages.ui

/** The Back down that hides suggestions still owns its repeat and release. */
internal class ComposeBackPress {
    enum class Mode { PLATFORM, PICKER, SUGGESTIONS }
    enum class Action { PLATFORM, CONSUME, HIDE_SUGGESTIONS, EXIT_PICKER }

    private data class Press(val key: KeypadPressIdentity, val exitAllowed: Boolean)
    private var owned: Press? = null

    fun down(key: KeypadPressIdentity, mode: Mode, repeat: Int, available: Boolean): Action {
        if (repeat != 0) return if (owned?.key == key || mode != Mode.PLATFORM) Action.CONSUME else Action.PLATFORM
        owned = null
        if (mode == Mode.PLATFORM) return Action.PLATFORM
        if (!available) return Action.CONSUME
        owned = Press(key, exitAllowed = mode == Mode.PICKER)
        return if (mode == Mode.SUGGESTIONS) Action.HIDE_SUGGESTIONS else Action.CONSUME
    }

    fun up(key: KeypadPressIdentity, mode: Mode, available: Boolean): Action {
        val prior = owned
        if (prior?.key != key) return if (mode == Mode.PLATFORM) Action.PLATFORM else Action.CONSUME
        owned = null
        return if (available && prior.exitAllowed && mode == Mode.PICKER) Action.EXIT_PICKER else Action.CONSUME
    }

    /** Disarm navigation, but still swallow the release of the intercepted down. */
    fun interrupt() {
        owned = owned?.copy(exitAllowed = false)
    }
}
