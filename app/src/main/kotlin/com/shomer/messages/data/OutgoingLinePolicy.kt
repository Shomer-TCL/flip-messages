package com.shomer.messages.data

internal object OutgoingLinePolicy {
    const val LEGACY_SINGLE_LINE = -1

    private fun valid(id: Int): Boolean = id >= 0 && id != Int.MAX_VALUE

    /** An undefined/inactive default isn't permission to guess between subscriptions. */
    fun select(configured: Int, active: Collection<Int>, legacy: Boolean): Int? {
        if (legacy) return LEGACY_SINGLE_LINE
        val candidates = active.filter(::valid).distinct()
        return if (valid(configured)) configured.takeIf { it in candidates } else candidates.singleOrNull()
    }

    /** Never substitute the current default for the line recorded with a send. */
    fun reusable(pin: Int, active: Collection<Int>, legacy: Boolean): Boolean =
        if (legacy) pin == LEGACY_SINGLE_LINE else valid(pin) && pin in active
}
