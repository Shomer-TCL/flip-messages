package com.shomer.messages.data

import com.shomer.messages.util.AutoReplyDispatchGate

/**
 * A private, bounded, short-lived admission ticket. It carries no message
 * body, address, reply text or raw configuration. Never reconstructed from
 * an inbox scan. Claiming it precedes all queue/transport operations.
 */
internal data class AutoReplyTicket(
    val nonce: String,
    val messageId: Long,
    val conversationId: Long,
    val sourceProof: String,
    val configurationProof: String,
    val blocked: Boolean,
    val receivedAt: Long,
    val delayMs: Long,
    val wallAt: Long,
    val bootCount: Int
) {
    val dueAt: Long get() = receivedAt + delayMs

    fun fresh(now: Long, wallNow: Long, currentBoot: Int): Boolean {
        if (!AutoReplyFreshness.canAccept(receivedAt, now, delayMs) ||
            wallNow < wallAt || (bootCount >= 0 && currentBoot != bootCount)) return false
        // On old Android / restricted devices the boot counter may not exist.
        // Never revive a ticket after a reboot or a wall-clock regression.
        return bootCount >= 0 || kotlin.math.abs((wallNow - wallAt) - (now - receivedAt)) <= 30_000L
    }

    fun ready(now: Long, wallNow: Long, currentBoot: Int) =
        fresh(now, wallNow, currentBoot) && now >= dueAt

    fun encode() = listOf(nonce, messageId, conversationId, sourceProof, configurationProof,
        if (blocked) 1 else 0, receivedAt, delayMs, wallAt, bootCount).joinToString(":")

    companion object {
        private val nonceFormat = Regex("[0-9a-f-]{36}")
        private val proofFormat = Regex("[0-9a-f]{64}")

        fun decode(value: String?): AutoReplyTicket? = runCatching {
            val p = requireNotNull(value).split(':')
            require(p.size == 10 && nonceFormat.matches(p[0]) && proofFormat.matches(p[3]) &&
                proofFormat.matches(p[4]) && p[5] in setOf("0", "1"))
            AutoReplyTicket(p[0], p[1].toLong(), p[2].toLong(), p[3], p[4], p[5] == "1",
                p[6].toLong(), p[7].toLong(), p[8].toLong(), p[9].toInt()).also {
                require(it.messageId > 0 && it.conversationId > 0 && it.receivedAt >= 0 &&
                    it.receivedAt <= Long.MAX_VALUE - AutoReplyFreshness.MAX_CONFIGURED_DELAY_MS &&
                    it.delayMs in 0..AutoReplyFreshness.MAX_CONFIGURED_DELAY_MS && it.wallAt > 0 &&
                    it.bootCount >= -1)
            }
        }.getOrNull()

        /** Sort both preference keys and string-set values; never depend on
         * SharedPreferences hash iteration order across process restarts. */
        fun configurationProof(values: Map<String, *>): String {
            val fields = ArrayList<Any?>()
            for ((key, value) in values.toSortedMap()) {
                fields.add(key)
                when (value) {
                    is Set<*> -> {
                        fields.add("set")
                        val items = value.map { require(it is String); it }.sorted()
                        fields.add(items.size)
                        fields.addAll(items)
                    }
                    null -> fields.add("null")
                    else -> {
                        fields.add(value.javaClass.name)
                        fields.add(value.toString())
                    }
                }
            }
            return AutoReplyDispatchGate.token(*fields.toTypedArray())
        }
    }
}
