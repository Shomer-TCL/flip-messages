package com.shomer.messages.util

internal object AutoReplyAddressPolicy {
    private val shortCode = Regex("^[0-9]{3,7}$")
    // National emergency/public service numbers and carrier utility codes
    // that are identifiable without privileged carrier APIs. Unknown short
    // codes are never allowed unless the owner expressly opts in; Android's
    // own premium-SMS controls still apply at the actual carrier handoff.
    private val service = setOf("000", "100", "101", "102", "103", "104", "105", "106", "107",
        "108", "109", "110", "111", "112", "113", "114", "115", "116", "117", "118", "119",
        "120", "122", "123", "125", "128", "155", "191", "192", "193", "194", "195", "196",
        "197", "198", "199", "211", "311", "411", "511", "611", "711", "811", "911", "988", "999")
    fun isReplyableShortCode(value: String): Boolean = shortCode.matches(value) && value !in service
    private val phone = Regex("^\\+?[0-9() .-]+$")
    fun isOrdinaryPhone(value: String): Boolean =
        value.length <= 40 && phone.matches(value) && value.count { it in '0'..'9' } in 8..15
}
