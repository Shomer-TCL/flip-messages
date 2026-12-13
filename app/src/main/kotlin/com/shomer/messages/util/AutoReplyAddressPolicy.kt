package com.shomer.messages.util

internal object AutoReplyAddressPolicy {
    private val phone = Regex("^\\+?[0-9() .-]+$")
    fun isOrdinaryPhone(value: String): Boolean =
        value.length <= 40 && phone.matches(value) && value.count { it in '0'..'9' } in 8..15
}
