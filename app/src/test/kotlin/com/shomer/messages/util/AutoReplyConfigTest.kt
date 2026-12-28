package com.shomer.messages.util

import org.junit.Assert.*
import org.junit.Test

class AutoReplyConfigTest {
    @Test fun invalidStoredTimingNeverEnablesUnintendedReplyOrAffectsOtherChannel() {
        assertTrue(AutoReplyConfig.validTiming(emptyMap<String, Any>(), false))
        assertTrue(AutoReplyConfig.validTiming(emptyMap<String, Any>(), true))
        listOf("-1", "121", "junk", "", 5).forEach { invalid ->
            val values = mapOf("ar_delay_seconds" to invalid)
            assertFalse(AutoReplyConfig.validTiming(values, false))
            assertTrue(AutoReplyConfig.validTiming(values, true))
        }
        val blocked = mapOf("ar_blocked_frequency" to "interval", "ar_blocked_interval_value" to "0")
        assertFalse(AutoReplyConfig.validTiming(blocked, true))
        assertTrue(AutoReplyConfig.validTiming(blocked, false))
        assertFalse(AutoReplyConfig.validTiming(blocked + ("ar_blocked_interval_value" to "1") +
            ("ar_blocked_interval_unit" to "garbage"), true))
        assertTrue(AutoReplyConfig.validTiming(blocked + ("ar_blocked_frequency" to "once_conversation"), true))
    }

    @Test fun audienceTypoMustNotSilentlyWidenBlacklist() {
        assertTrue(AutoReplyConfig.validAudience(""))
        assertTrue(AutoReplyConfig.validAudience(" +1 (212) 555-0100, 212-555-0200, "))
        listOf("Alice", "212-555-0100;212-555-0200", "212-555-0100, 55501O0", "911", "+12345")
            .forEach { assertFalse(it, AutoReplyConfig.validAudience(it)) }
    }

    @Test fun exactAliasesIncludeOldFormattingButNeverJustSuffixOrAnotherChannel() {
        val canonical = "+12125550100"
        fun normalize(s: String): String = when (s) {
            "2125550100", "1 (212) 555-0100", canonical -> canonical
            else -> s
        }
        val keys = listOf("ar_off_2125550100", "ar_msg_1 (212) 555-0100", "ar_off_5550100",
            "ar_last_2125550100", "ar_off_+442125550100", "ar_msg_+12125550100")
        val result = AutoReplyConfig.matchingAliases(listOf(canonical), keys,
            listOf("ar_off_", "ar_msg_"), canonical, ::normalize)
        assertEquals(listOf(canonical, "1 (212) 555-0100", "2125550100"), result.toList())
    }
}
