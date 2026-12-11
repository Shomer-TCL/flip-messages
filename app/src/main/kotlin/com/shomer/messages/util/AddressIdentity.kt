package com.shomer.messages.util

import java.util.Locale

internal object AddressIdentity {
    /** A suffix is never enough to identify the other end of a conversation. */
    fun canonical(address: String, e164: (String) -> String?): String {
        val raw = address.trim()
        if (raw.contains('@')) return raw.lowercase(Locale.ROOT)
        if (raw.any { !it.isDigit() && !it.isWhitespace() && it !in "+().-*#" }) {
            return raw.lowercase(Locale.ROOT)
        }
        val digits = raw.mapNotNull { c ->
            Character.digit(c, 10).takeIf { it >= 0 }?.digitToChar()
        }.joinToString("")
        if (digits.isEmpty()) return raw.lowercase(Locale.ROOT)
        if ('*' in raw || '#' in raw) return raw.filter { it.isDigit() || it in "*#" }
        if (raw.startsWith('+')) return "+$digits"
        // E.164 conversion uses Android's numbering rules for the SIM region.
        // Not every digit string is a full number (short codes stay distinct).
        return if (digits.length >= 7) e164(digits)?.takeIf { it.startsWith('+') } ?: digits else digits
    }

    fun setKey(addresses: Collection<String>, normalize: (String) -> String): String =
        "v2:" + addresses.map(normalize).filter(String::isNotBlank).distinct().sorted()
            .joinToString(",") { it.replace("%", "%25").replace(",", "%2C") }

    /** Used only to locate a legacy candidate; the caller must verify the full stored addresses. */
    fun legacy(address: String): String {
        val a = address.trim()
        if ('@' in a) return a.lowercase(Locale.ROOT)
        val digits = a.filter(Char::isDigit)
        return if (digits.isEmpty()) a.lowercase(Locale.ROOT) else digits.takeLast(10)
    }
}
