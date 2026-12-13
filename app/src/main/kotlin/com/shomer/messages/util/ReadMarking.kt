package com.shomer.messages.util

/** A read inferred from viewing never marks a prefix. Explicit Mark all is a different operation. */
object ReadMarking {
    fun isMeaningfullyVisible(rowTop: Int, rowBottom: Int, viewportTop: Int, viewportBottom: Int): Boolean {
        val row = rowBottom.toLong() - rowTop
        val viewport = viewportBottom.toLong() - viewportTop
        if (row <= 0 || viewport <= 0) return false
        val intersection = minOf(rowBottom, viewportBottom).toLong() - maxOf(rowTop, viewportTop)
        return intersection > 0 && intersection * 2 >= minOf(row, viewport)
    }

    fun exactIncoming(visibleIncoming: Set<Long>, visibleParents: Set<Long>,
        hiddenTargets: Map<Long, Long>, loadedIncoming: Set<Long>): Set<Long> =
        visibleIncoming + hiddenTargets.asSequence()
            .filter { (reaction, target) -> reaction in loadedIncoming && target in visibleParents }
            .map { it.key }.toSet()
}
