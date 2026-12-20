package com.shomer.messages.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** The inbox owns a separate one-off draft; do not overwrite the conversation's composer. */
internal class InboxScheduleDraft : ViewModel() {
    data class State(val convoId: Long, val stage: Stage = Stage.EDITING)
    enum class Stage { EDITING, SUBMITTING, FAILED, ACCEPTED }

    private val current = MutableStateFlow<State?>(null)
    val state = current.asStateFlow()
    var text: String = ""
        private set

    fun open(convoId: Long) {
        if (current.value != null) return
        text = ""
        current.value = State(convoId)
    }

    fun saveText(value: String) {
        if (current.value?.stage != Stage.SUBMITTING) text = value
    }

    fun submit(enqueue: suspend (Long, String) -> Boolean) {
        val previous = current.value ?: return
        if (previous.stage != Stage.EDITING || text.isBlank()) return
        val body = text
        current.value = previous.copy(stage = Stage.SUBMITTING)
        viewModelScope.launch {
            val queued = try {
                enqueue(previous.convoId, body)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (queued) text = ""
            current.value = previous.copy(stage = if (queued) Stage.ACCEPTED else Stage.FAILED)
        }
    }

    fun retryEditing() {
        val previous = current.value ?: return
        if (previous.stage == Stage.FAILED) current.value = previous.copy(stage = Stage.EDITING)
    }

    fun close() {
        if (current.value?.stage == Stage.SUBMITTING) return
        current.value = null
        text = ""
    }
}
