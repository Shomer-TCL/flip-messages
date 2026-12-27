package com.shomer.messages.util

/** A single normalized decision for every local chat admission. Policy is not
 * transport status and does not modify Android's call/number blocklist. */
internal class MessagingPolicy(
    val mode: String,
    whitelist: Set<String>,
    blacklist: Set<String>,
    val allowContacts: Boolean,
    val allowCodes: Boolean,
    private val normalize: (String) -> String
) {
    private fun key(addresses: Collection<String>) = AddressIdentity.setKey(addresses, normalize)
    private val white = whitelist.mapTo(HashSet()) { ChatFilter.key(it, normalize) }
    private val black = blacklist.mapTo(HashSet()) { ChatFilter.key(it, normalize) }

    private fun members(addresses: Collection<String>) = addresses.map(normalize)
        .filter(String::isNotBlank).toSet()

    /**
     * Explicit group membership is its own whitelist entry. Contact admission
     * requires every destination to be a contact. A blacklist also extends to
     * each individual group recipient: never silently deliver to a subset.
     */
    fun allows(chat: Collection<String>, actual: Collection<String> = chat,
               isContact: (String) -> Boolean = { false }): Boolean {
        val all = members(chat)
        val targets = members(actual)
        if (all.isEmpty() || targets.isEmpty() || !all.containsAll(targets)) return false
        return when (mode) {
            ChatFilter.WHITELIST -> key(chat) in white ||
                (allowContacts && actual.all(isContact))
            ChatFilter.BLACKLIST -> key(chat) !in black && key(actual) !in black &&
                actual.none { key(listOf(it)) in black }
            ChatFilter.OFF -> true
            else -> false
        }
    }

    enum class Kind { NORMAL, CODE_ONLY, BLOCKED }
    data class Incoming(val kind: Kind, val code: String = "")

    /** The OTP exception is strictly a view of one extracted token, never an
     * authorization to transmit, display attachments or expose other text. */
    fun incoming(chat: Collection<String>, body: String, keywordBlocked: Boolean,
                 isContact: (String) -> Boolean = { false }): Incoming {
        if (keywordBlocked) return Incoming(Kind.BLOCKED)
        if (allows(chat, isContact = isContact)) return Incoming(Kind.NORMAL)
        if (mode == ChatFilter.WHITELIST && allowCodes) {
            VerificationCodes.extract(body)?.token?.let { return Incoming(Kind.CODE_ONLY, it) }
        }
        return Incoming(Kind.BLOCKED)
    }
}
