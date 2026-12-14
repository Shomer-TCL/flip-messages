package com.shomer.messages.ui

/** Keep focus on the next removal control, or the preceding last row. */
internal fun numberRemovalFocusIndex(removedIndex: Int, remainingCount: Int): Int? =
    if (removedIndex < 0 || remainingCount <= 0) null else removedIndex.coerceAtMost(remainingCount - 1)
