package com.shomer.messages.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreadWindowPolicyTest {
    @Test fun everySliceIsContiguousBoundedAndKeepsItsAnchor() {
        for (size in 0..300) for (anchor in -1 until size) for (older in listOf(true, false)) {
            val range = ThreadWindowPolicy.boundedRange(size, 180, anchor, older)
            assertEquals(minOf(size, 180), range.count())
            assertTrue(range.none { it !in 0 until size })
            if (anchor >= 0) assertTrue(anchor in range)
        }
    }

    @Test fun deepHistoryCanPageBothWaysWithoutGrowingOrLosingTheVisibleRow() {
        var rows = (9940..9999).toList()
        repeat(100) {
            val anchor = rows.first()
            val adjacent = (anchor - 60 until anchor).toList()
            val candidates = adjacent + rows
            rows = candidates.slice(ThreadWindowPolicy.boundedRange(candidates.size, 180, 60, true))
            assertTrue(anchor in rows)
            assertEquals(anchor - 60, rows.first())
            assertTrue(rows.size <= 180)
        }
        repeat(95) {
            val anchor = rows.last()
            val candidates = rows + (anchor + 1..anchor + 60)
            rows = candidates.slice(ThreadWindowPolicy.boundedRange(candidates.size, 180, rows.lastIndex, false))
            assertTrue(anchor in rows)
            assertEquals(anchor + 60, rows.last())
            assertTrue(rows.size <= 180)
        }
    }

    @Test fun aReaderWhoReversesDuringPrefetchIsNotEvicted() {
        val anchor = 230
        val keep = ThreadWindowPolicy.boundedRange(240, 180, anchor, towardOlder = true)
        assertTrue(anchor in keep)
        assertTrue(keep.first > 0)
    }
    @Test fun incomingBurstDoesNotEvictFocusedTailBubble() {
        val prior=(1..180).toList()
        val focused=prior.last()
        val arrived=(181..240).toList()
        val candidates=prior+arrived
        val kept=candidates.slice(ThreadWindowPolicy.boundedRange(
            candidates.size,180,candidates.indexOf(focused),towardOlder=false))
        assertTrue(focused in kept)
        assertTrue(kept.containsAll(arrived))
        assertEquals(180,kept.size)
    }
}
