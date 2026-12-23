package com.shomer.messages.util

/**
 * The whitelist / blacklist of chats. Only this app is affected: the phone's own
 * blocked numbers are never read or written here, so calls keep coming through.
 *
 * An entry is one chat: the addresses of its members joined with "|", as in the
 * conversation itself. A person and a group with that person are two entries.
 */
internal object ChatFilter {
    const val OFF = "off"
    const val WHITELIST = "whitelist"
    const val BLACKLIST = "blacklist"
    val MODES = setOf(OFF, WHITELIST, BLACKLIST)

    /** Same number with or without +1, spaces or dashes: same key. */
    fun key(entry: String, normalize: (String) -> String): String =
        AddressIdentity.setKey(entry.split("|").filter { it.isNotBlank() }, normalize)

    /** True: the chat leaves the lists and stays silent. Nothing is deleted. */
    fun filtersOut(mode: String, onWhitelist: Boolean, onBlacklist: Boolean,
                   contactsAllowed: Boolean, hasContact: Boolean): Boolean = when (mode) {
        WHITELIST -> !onWhitelist && !(contactsAllowed && hasContact)
        BLACKLIST -> onBlacklist
        else -> false
    }

    /** Not on the whitelist: the chat shows nowhere in the app, not even under Filtered chats. */
    fun walls(mode: String, filteredOut: Boolean): Boolean = filteredOut && mode == WHITELIST

    /** Only a whitelist can let a code through; a blacklisted chat stays silent. */
    fun letsCodeThrough(mode: String, codesAllowed: Boolean, filtered: Boolean, body: String): Boolean =
        filtered && codesAllowed && mode == WHITELIST && VerificationCodes.isCode(body)

    fun add(list: Set<String>, entry: String, normalize: (String) -> String): Set<String> {
        val key = key(entry, normalize)
        return if (list.any { key(it, normalize) == key }) list else list + entry
    }

    fun remove(list: Set<String>, entry: String, normalize: (String) -> String): Set<String> {
        val key = key(entry, normalize)
        return list.filterTo(LinkedHashSet()) { key(it, normalize) != key }
    }
}
