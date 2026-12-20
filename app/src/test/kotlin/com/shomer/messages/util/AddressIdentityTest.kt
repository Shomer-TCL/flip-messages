package com.shomer.messages.util

import org.junit.Assert.*
import org.junit.Test

class AddressIdentityTest {
    private val canonical: (String) -> String = { address ->
        AddressIdentity.canonical(address) { digits ->
            if (digits.length == 10) "+1" + digits else null
        }
    }

    @Test fun equalSuffixesDoNotJoinDifferentCountries() {
        val us = "+1 212 555 0100"
        val other = "+44 2125550100"
        assertEquals(AddressIdentity.legacy(us), AddressIdentity.legacy(other))
        assertNotEquals(canonical(us), canonical(other))
        assertNotEquals(AddressIdentity.setKey(listOf(us), canonical), AddressIdentity.setKey(listOf(other), canonical))
    }

    @Test fun verifiedNationalFormCanJoinEquivalentInternationalForm() {
        val national = "(212) 555-0100"
        val global = "+1 212 555 0100"
        assertEquals(canonical(global), canonical(national))
        assertEquals(AddressIdentity.setKey(listOf(global, "A@example.com"), canonical),
            AddressIdentity.setKey(listOf("a@example.com", national, global), canonical))
    }

    @Test fun serviceAndShortCodesAreNotRewritten() {
        assertEquals("112", canonical("112"))
        assertEquals("*123#", canonical("*123#"))
        assertEquals("bank-name", canonical("Bank-Name"))
        assertEquals("+12125550100", canonical("+١٢١٢٥٥٥٠١٠٠"))
    }
}
