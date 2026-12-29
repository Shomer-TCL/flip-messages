package com.shomer.messages.sms

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Flip 2 has scarce codec and heap resources. A queued send waits without
 * holding a Room transaction or attachment lock; its durable row stays visible.
 * This admission is for expensive preparation, never interactive media viewing. */
internal object OutboundMediaBudget {
    private val slot = Semaphore(1)
    suspend fun <T> prepare(block: suspend () -> T): T = slot.withPermit { block() }
}
