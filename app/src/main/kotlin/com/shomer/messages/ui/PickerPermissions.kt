package com.shomer.messages.ui

import java.util.IdentityHashMap

/** The platform permits one permission panel per Activity. Results never transfer between owners. */
internal class PickerPermissions<Owner : Any, Continuation : Any> {
    private data class Pending<C>(val code: Int, val continuation: C)
    private val pending = IdentityHashMap<Owner, Pending<Continuation>>()

    fun begin(owner: Owner, code: Int, continuation: Continuation): Boolean {
        if (pending.containsKey(owner)) return false
        pending[owner] = Pending(code, continuation)
        return true
    }

    fun take(owner: Owner, code: Int): Continuation? {
        val request = pending[owner] ?: return null
        if (request.code != code) return null
        pending.remove(owner)
        return request.continuation
    }

    fun clear(owner: Owner) {
        pending.remove(owner)
    }
}
