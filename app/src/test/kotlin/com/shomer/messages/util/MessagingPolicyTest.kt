package com.shomer.messages.util

import org.junit.Assert.*
import org.junit.Test

class MessagingPolicyTest {
    private val one = "7185551234"
    private val two = "8455553456"
    private val group = listOf(one, two)
    private val canonical = { s: String -> s.filter(Char::isDigit).takeLast(10) }
    private fun p(mode: String, white: Set<String> = emptySet(), black: Set<String> = emptySet(),
                  contacts: Boolean = false, codes: Boolean = false) =
        MessagingPolicy(mode, white, black, contacts, codes, canonical)

    @Test fun explicitGroupPermissionAndIndividualBlacklistAreNotPartialSends() {
        assertTrue(p(ChatFilter.WHITELIST, setOf(group.joinToString("|"))).allows(group))
        assertFalse(p(ChatFilter.WHITELIST, setOf(one)).allows(group))
        assertFalse(p(ChatFilter.BLACKLIST, black = setOf(two)).allows(group))
        assertFalse(p(ChatFilter.BLACKLIST, black = setOf(group.joinToString("|"))).allows(group))
        assertFalse(p(ChatFilter.BLACKLIST, black = setOf(two)).allows(group, listOf("2125551111")))
        assertTrue(p(ChatFilter.OFF).allows(group))
    }

    @Test fun allowContactsRequiresEveryActualDestination() {
        val policy = p(ChatFilter.WHITELIST, contacts = true)
        assertFalse(policy.allows(group, isContact = { it == one }))
        assertTrue(policy.allows(group, isContact = { true }))
        assertFalse(policy.allows(listOf(two), isContact = { false }))
    }

    @Test fun codesAreIncomingOnlyAndKeywordBlockWins() {
        val text = "Your verification code is 482913. Unrelated text."
        val policy = p(ChatFilter.WHITELIST, codes = true)
        val hit = policy.incoming(listOf(one), text, false)
        assertEquals(MessagingPolicy.Kind.CODE_ONLY, hit.kind)
        assertEquals("482913", hit.code)
        assertFalse(policy.allows(listOf(one)))
        assertEquals(MessagingPolicy.Kind.BLOCKED, policy.incoming(listOf(one), text, true).kind)
        assertEquals(MessagingPolicy.Kind.BLOCKED, p(ChatFilter.WHITELIST).incoming(listOf(one), text, false).kind)
        assertEquals(MessagingPolicy.Kind.BLOCKED, p(ChatFilter.BLACKLIST, black = setOf(one), codes = true)
            .incoming(listOf(one), text, false).kind)
        assertEquals(MessagingPolicy.Kind.NORMAL, p(ChatFilter.OFF).incoming(listOf(one), text, false).kind)
    }
}
