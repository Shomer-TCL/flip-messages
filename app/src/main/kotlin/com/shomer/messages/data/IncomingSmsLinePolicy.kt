package com.shomer.messages.data

/** Resolve receiving-line evidence before granting any automatic use of the radio.
 * A missing extra (or Android's INVALID_SUBSCRIPTION_ID) carries no line
 * evidence; a malformed or contradictory positive extra is different.
 * Do not consult the current default SMS line: that is not receipt evidence. */
internal object IncomingSmsLinePolicy {
    // -1 means the legacy single-line API when positively selected. A separate
    // value is needed for a denied resolution so older devices fail closed too.
    const val UNVERIFIED = -2

    enum class Reason {
        EXPLICIT, VERIFIED_PROVIDER, SOLE_ACTIVE, LEGACY_SINGLE_LINE,
        INVALID_EXPLICIT, CONFLICTING_EXPLICIT, INVALID_PROVIDER, CONFLICTING_PROVIDER,
        INACTIVE_LINE, NO_ACTIVE, MULTIPLE_ACTIVE, LEGACY_EXPLICIT_UNPINNABLE
    }

    data class Resolution(val line: Int?, val reason: Reason) {
        val storedLine: Int get() = line ?: UNVERIFIED
    }

    private fun valid(line: Int): Boolean = line >= 0 && line != Int.MAX_VALUE

    // SubscriptionManager.INVALID_SUBSCRIPTION_ID = -1 means unavailable,
    // rather than identifying another line. Deliberately NOT true for the
    // default-subscription sentinel (Int.MAX_VALUE) or arbitrary negatives.
    private fun unknown(raw: Any?): Boolean =
        (raw is Int && raw == -1) || (raw is Long && raw == -1L)

    /** Android's subscription IDs are integers. Accept exact integral Long
     * values from vendor extras too, but never a slot index or text coercion. */
    private fun explicit(raw: Any?): Int? = when (raw) {
        is Int -> raw.takeIf(::valid)
        is Long -> raw.takeIf { it in 0L until Int.MAX_VALUE.toLong() }?.toInt()
        else -> null
    }

    /** [rawExtras] includes null/malformed values for PRESENT extra keys; empty
     * means no receiving-line evidence supplied. The standard -1 sentinel is
     * also absent evidence, even alongside a positive ID. [verifiedProvider] is usable
     * only for an independently established native arrival row, never a
     * provider default assigned to an SMS row we ourselves just inserted. */
    fun resolve(rawExtras: List<Any?>, active: Collection<Int>, legacy: Boolean,
                verifiedProvider: Int? = null): Resolution {
        val parsed = rawExtras.filterNot(::unknown).map(::explicit)
        if (parsed.any { it == null }) return Resolution(null, Reason.INVALID_EXPLICIT)
        val unique = parsed.filterNotNull().distinct()
        if (unique.size > 1) return Resolution(null, Reason.CONFLICTING_EXPLICIT)
        val raw = unique.singleOrNull()
        val provider = verifiedProvider?.takeUnless { it == -1 }
        if (provider != null && !valid(provider))
            return Resolution(null, Reason.INVALID_PROVIDER)
        if (raw != null && provider != null && raw != provider)
            return Resolution(null, Reason.CONFLICTING_PROVIDER)
        val evidence = raw ?: provider
        if (legacy) {
            // The legacy transport cannot target an explicit subscription ID.
            // Retain the app's existing single-line mode only without such evidence.
            return if (evidence == null)
                Resolution(OutgoingLinePolicy.LEGACY_SINGLE_LINE, Reason.LEGACY_SINGLE_LINE)
            else Resolution(null, Reason.LEGACY_EXPLICIT_UNPINNABLE)
        }
        val live = active.filter(::valid).distinct()
        if (evidence != null) return if (evidence in live)
            Resolution(evidence, if (raw != null) Reason.EXPLICIT else Reason.VERIFIED_PROVIDER)
        else Resolution(null, Reason.INACTIVE_LINE)

        return when (live.size) {
            0 -> Resolution(null, Reason.NO_ACTIVE)
            1 -> Resolution(live.single(), Reason.SOLE_ACTIVE)
            else -> Resolution(null, Reason.MULTIPLE_ACTIVE)
        }
    }

    /** An exact readback of our own provider insert can contradict a pin but
     * cannot authorize a new one. A missing/unsupported column is just absent;
     * only a positive conflicting line is independent reason to refuse. */
    fun readbackConflicts(storedLine: Int, providerLine: Int?): Boolean =
        valid(storedLine) && providerLine != null && valid(providerLine) && storedLine != providerLine
}
