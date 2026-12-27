package com.shomer.messages.util

import org.junit.Assert.*
import org.junit.Test

class AutoReplyAddressPolicyTest {
    @Test fun knownGatewayAndAbbreviatedSendersAreNeverAutomaticallyAnswered() {
        assertTrue(AutoReplyAddressPolicy.isOrdinaryPhone("+1 (212) 555-0100"))
        assertTrue(AutoReplyAddressPolicy.isOrdinaryPhone("212-555-0100"))
        listOf("012345", "+1234567", "5550100@example.com", "CALL-18005550101", "*123456789", "1/212/5550100", "112+2223333")
            .forEach { assertFalse(it, AutoReplyAddressPolicy.isOrdinaryPhone(it)) }
    }
    @Test fun optedInShortCodeMustBeAnExactNonServiceNumericAddress() {
        listOf("1234", "54321", "012345", "1234567").forEach {
            assertTrue(it, AutoReplyAddressPolicy.isReplyableShortCode(it))
        }
        listOf("911", "112", "988", "611", "000", "+1234", "12 34", "A12345",
            "12345@example.com", "12345678", "12", "１２３４", "*123", "123#").forEach {
            assertFalse(it, AutoReplyAddressPolicy.isReplyableShortCode(it))
        }
    }
}
