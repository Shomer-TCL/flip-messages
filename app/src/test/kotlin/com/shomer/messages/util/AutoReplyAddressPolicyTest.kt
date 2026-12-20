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
}
