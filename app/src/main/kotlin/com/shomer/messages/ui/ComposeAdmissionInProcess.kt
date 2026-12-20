package com.shomer.messages.ui

import kotlinx.coroutines.flow.MutableStateFlow

/** UI-only handoff while a process prepares durable custody; never permission to enqueue. */
internal object ComposeAdmissionInProcess {
    private val state = MutableStateFlow<Map<ComposeAdmissionJournal.Owner, String>>(emptyMap())
    val running: kotlinx.coroutines.flow.StateFlow<Map<ComposeAdmissionJournal.Owner, String>> = state

    @Synchronized
    fun start(owner: ComposeAdmissionJournal.Owner, token: String): Boolean {
        if (owner in state.value) return false
        state.value = state.value + (owner to token)
        return true
    }

    @Synchronized
    fun finish(owner: ComposeAdmissionJournal.Owner, token: String) {
        if (state.value[owner] == token) state.value = state.value - owner
    }
}
