package com.shomer.messages.util

import org.junit.Assert.*
import org.junit.Test

class ChatFilterTest {
    // The phone's own number rules, for a US SIM.
    private val us = { a: String -> AddressIdentity.canonical(a) { d ->
        when { d.length == 10 -> "+1$d"; d.length == 11 && d.startsWith("1") -> "+$d"; else -> null } } }

    private fun out(mode: String, white: Boolean = false, black: Boolean = false,
                    contacts: Boolean = false, contact: Boolean = false) =
        ChatFilter.filtersOut(mode, white, black, contacts, contact)

    @Test fun whitelistShowsOnlyWhatIsOnIt() {
        assertFalse(out(ChatFilter.WHITELIST, white = true))
        assertTrue(out(ChatFilter.WHITELIST))
        assertTrue(out(ChatFilter.WHITELIST, contact = true))
        assertFalse(out(ChatFilter.WHITELIST, contacts = true, contact = true))
        assertTrue(out(ChatFilter.WHITELIST, contacts = true))
    }

    @Test fun blacklistHidesOnlyWhatIsOnItAndOffHidesNothing() {
        assertTrue(out(ChatFilter.BLACKLIST, black = true))
        assertTrue(out(ChatFilter.BLACKLIST, black = true, contacts = true, contact = true))
        assertFalse(out(ChatFilter.BLACKLIST))
        assertFalse(out(ChatFilter.OFF, black = true))
        assertFalse(out("nonsense", black = true))
    }

    @Test fun sameNumberInAnyFormIsOneEntry() {
        val list = ChatFilter.add(setOf("+17185551234"), "(718) 555-1234", us)
        assertEquals(setOf("+17185551234"), list)
        assertEquals(emptySet<String>(), ChatFilter.remove(list, "17185551234", us))
    }

    @Test fun shortCodesNamesAndGroupsStayTheirOwnEntries() {
        assertNotEquals(ChatFilter.key("22395", us), ChatFilter.key("32239", us))
        assertEquals(ChatFilter.key("CHASE", us), ChatFilter.key("Chase", us))
        val group = "7185551234|8455551234"
        assertEquals(ChatFilter.key("+18455551234|+17185551234", us), ChatFilter.key(group, us))
        assertNotEquals(ChatFilter.key("7185551234", us), ChatFilter.key(group, us))
        assertEquals(setOf("7185551234"), ChatFilter.remove(setOf("7185551234", group), group, us))
    }

    @Test fun codesPassOnlyAWhitelistWithTheSwitchOn() {
        val code = "Your verification code is 482913"
        assertTrue(ChatFilter.letsCodeThrough(ChatFilter.WHITELIST, true, true, code))
        assertFalse(ChatFilter.letsCodeThrough(ChatFilter.WHITELIST, false, true, code))
        assertFalse(ChatFilter.letsCodeThrough(ChatFilter.BLACKLIST, true, true, code))
        assertFalse(ChatFilter.letsCodeThrough(ChatFilter.WHITELIST, true, false, code))
        assertFalse(ChatFilter.letsCodeThrough(ChatFilter.WHITELIST, true, true, "See you at 8"))
    }

    @Test fun onlyTheWhitelistTakesAChatOutOfSight() {
        assertTrue(ChatFilter.walls(ChatFilter.WHITELIST, true))
        assertFalse(ChatFilter.walls(ChatFilter.WHITELIST, false))
        assertFalse(ChatFilter.walls(ChatFilter.BLACKLIST, true))
        assertFalse(ChatFilter.walls(ChatFilter.OFF, true))
    }
}
