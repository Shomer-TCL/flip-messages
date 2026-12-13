package com.shomer.messages.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Serializes provider reconciliation with restore, without holding up direct inbound delivery. */
internal class RestoreInterlock {
    val sync = Mutex()
    private val retention = Mutex()
    @Volatile private var owner: Any? = null
    val restoring: Boolean get() = owner != null

    suspend fun begin(token: Any) {
        sync.lock(token)
        try {
            owner = token
            // Drain any deletion already admitted before the first restore write.
            retention.withLock { }
        } catch (t: Throwable) {
            end(token)
            throw t
        }
    }

    fun requireOwner(token: Any) {
        check(owner === token && sync.holdsLock(token))
    }

    fun end(token: Any) {
        requireOwner(token)
        owner = null
        sync.unlock(token)
    }

    suspend fun <T> retain(skip: T, action: suspend () -> T): T =
        if (restoring) skip else retention.withLock {
            if (restoring) skip else action()
        }
}
