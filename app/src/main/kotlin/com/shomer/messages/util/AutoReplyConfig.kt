package com.shomer.messages.util

/** A damaged, out-of-range or unknown persisted rule is not permission to
 * send immediately or more often than the owner selected. Absent keys are
 * the existing first-run defaults; a disabled/irrelevant rule is independent. */
internal object AutoReplyConfig {
    fun validTiming(values: Map<String, *>, blocked: Boolean): Boolean {
        val prefix = if (blocked) "ar_blocked_" else "ar_"
        fun value(key: String, default: String): String? =
            if (values.containsKey(prefix + key)) values[prefix + key] as? String else default
        val frequency = value("frequency", "once_conversation")
        val delay = value("delay_seconds", "5")?.trim()?.toIntOrNull()
        if (delay == null || delay !in 0..120) return false
        if (frequency !in setOf("once_conversation", "interval", "every")) return false
        if (frequency != "interval") return true
        val interval = value("interval_value", "1")?.trim()?.toIntOrNull()
        return interval != null && interval in 1..10_000 &&
            value("interval_unit", "hours") in setOf("minutes", "hours", "days", "weeks", "months")
    }

    /** Exact aliases from persisted keys; no last-N-digit matching. Keep the
     * canonical key first and make remaining legacy precedence deterministic. */
    fun matchingAliases(initial: Collection<String>, keys: Collection<String>, prefixes: List<String>,
                        canonical: String, normalize: (String) -> String): Set<String> {
        val matches = linkedSetOf<String>()
        initial.filter(String::isNotBlank).forEach { matches.add(it) }
        if (canonical.isBlank()) return matches
        keys.forEach { name ->
            val prefix = prefixes.firstOrNull(name::startsWith) ?: return@forEach
            val alias = name.removePrefix(prefix)
            if (alias.isNotBlank() && normalize(alias) == canonical) matches += alias
        }
        return linkedSetOf(canonical).apply {
            addAll(initial.filter(String::isNotBlank))
            addAll(matches.sorted())
        }
    }

    /** Only comma-separated ordinary phone numbers configure the normal
     * audience. In particular, a typo in an exclusion list cannot silently
     * widen the audience. Empty lists are an intentional supported setting. */
    fun validAudience(raw: String): Boolean =
        raw.split(',').map(String::trim).filter(String::isNotEmpty)
            .all(AutoReplyAddressPolicy::isOrdinaryPhone)
}
