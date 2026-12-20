package com.shomer.messages.data

/**
 * Match rows written before an interrupted restore, without replacing a
 * different recipient, direction or a body that happens to hash the same.
 */
internal data class RestoreSmsKey(
    val date: Long,
    val address: String,
    val body: String,
    val outgoing: Boolean
)
