package com.shomer.messages.ui

/** Cross-thread decisions only; native work never runs under this lock. */
internal class VoiceCaptureIntent {
    enum class Completion { KEEP, DROP, INTERRUPTED }

    private enum class State { OPENING, LIVE, STOPPED_EARLY, SEALING, INTERRUPTED, DISCARDED, FINISHED }
    private var state = State.OPENING

    @Synchronized fun mayOpen() = state == State.OPENING
    @Synchronized fun discarded() = state == State.DISCARDED

    @Synchronized fun didStart(): Boolean {
        if (state != State.OPENING) return false
        state = State.LIVE
        return true
    }

    @Synchronized fun requestSeal() {
        state = when (state) {
            State.OPENING -> State.STOPPED_EARLY
            State.LIVE -> State.SEALING
            else -> state
        }
    }

    @Synchronized fun discard() { state = State.DISCARDED }

    /** Late focus callbacks from an abandoned request must not discard a finished clip. */
    @Synchronized fun interrupt(): Boolean {
        if (state == State.FINISHED || state == State.DISCARDED || state == State.INTERRUPTED) return false
        state = State.INTERRUPTED
        return true
    }

    @Synchronized fun interrupted() = state == State.INTERRUPTED

    @Synchronized fun finish(): Completion {
        if (state == State.DISCARDED) return Completion.DROP
        val result = when (state) {
            State.LIVE, State.SEALING -> Completion.KEEP
            State.INTERRUPTED -> Completion.INTERRUPTED
            else -> Completion.DROP
        }
        state = State.FINISHED
        return result
    }
}
