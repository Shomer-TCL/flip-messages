package com.shomer.messages.sms

/** Release has no installation API or mutable test transport. */
internal object IncomingCarrierHooks {
    fun current(): IncomingMmsCarrier? = null
}
