package com.shomer.messages.data

import org.junit.Assert.*
import org.junit.Test

class RestoreSmsInventoryTest {
    private val id = RestoreSmsKey(1700000000000, "+12345678901", "Same", false)
    private val read = RestoreReadFlags(true, true)
    private val unread = RestoreReadFlags(false, false)
    private val seenUnread = RestoreReadFlags(false, true)

    private fun inventory(vararg flags: RestoreReadFlags): RestoreSmsInventory {
        val demand = IntArray(4)
        flags.forEach { RestoreSmsInventory.count(demand, it) }
        return RestoreSmsInventory(mapOf(id to demand))
    }

    @Test fun identicalArchiveRowsDoNotConsumeNewRowsInTheSameRun() {
        val stock = inventory(unread, unread)
        assertFalse(stock.take(id, unread))
        assertFalse(stock.take(id, unread))
    }

    @Test fun partialRestoreConsumesOnlyOneNativeCopy() {
        val stock = inventory(unread, unread, unread)
        stock.addNative(id, unread)
        stock.addNative(id, unread)
        assertTrue(stock.take(id, unread))
        assertTrue(stock.take(id, unread))
        assertFalse(stock.take(id, unread))
    }

    @Test fun existingReadRowCannotStealTheUnreadCopyBeforeALaterExactMatch() {
        val stock = inventory(unread, read)
        stock.addNative(id, read)
        assertFalse(stock.take(id, unread))
        assertTrue(stock.take(id, read))
    }

    @Test fun migratedFlagsPreserveSeenIndependentlyAndHandleLegacyDefault() {
        assertEquals(seenUnread, RestoreReadFlags.archived(false, true))
        assertEquals(unread, RestoreReadFlags.archived(false, null))
        assertEquals(read, RestoreReadFlags.archived(true, null))
    }

    @Test fun rerunDoesNotDuplicateANativeRowWhoseReadStateChanged() {
        val stock = inventory(unread)
        stock.addNative(id, read)
        assertTrue(stock.take(id, unread))
        assertFalse(stock.take(id, unread))
    }

    @Test fun wrongDirectionOrRecipientCannotConsumeANativeCopy() {
        val stock = inventory(read)
        stock.addNative(id.copy(outgoing = true), read)
        stock.addNative(id.copy(address = "+12345678902"), read)
        assertFalse(stock.take(id, read))
    }
    @Test fun lateRowsCoverOneExactOccurrenceAndNeverCountRestoreWrites() {
        val stock = LateSmsRestoreStock()
        val read = RestoreReadFlags(true, true)
        val unread = RestoreReadFlags(false, false)
        stock.exclude(11)
        val scan = stock.newScan().apply {
            offer(11, id, read)
            offer(12, id, read)
            offer(12, id, read)
        }
        assertFalse(scan.take(id.copy(body = "different"), read))
        assertFalse(scan.take(id, unread))
        assertTrue(scan.take(id, read))
        assertFalse(scan.take(id, read))
        assertFalse(stock.newScan().apply { offer(12, id, read) }.take(id, read))
    }
}
