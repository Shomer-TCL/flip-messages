package com.shomer.messages.sms

/** Exists only in debug source set. No external receiver or service exposes it. */
internal object IncomingCarrierHooks {
    @Volatile private var fake: IncomingMmsCarrier? = null
    fun current(): IncomingMmsCarrier? = fake
    fun installForInstrumentation(carrier: IncomingMmsCarrier?) { fake = carrier }
}
