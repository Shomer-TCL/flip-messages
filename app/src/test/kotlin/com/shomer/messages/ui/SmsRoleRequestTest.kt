package com.shomer.messages.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsRoleRequestTest {
    @Test fun launchModernDoesNotOpenASecondChooser() {
        val calls = mutableListOf<String>()
        assertTrue(launchSmsRoleRequest({ calls += "modern"; true }, { calls += "legacy" }))
        assertEquals(listOf("modern"), calls)
    }

    @Test fun missingOrFailedModernRouteUsesLegacyChooser() {
        val calls = mutableListOf<String>()
        assertTrue(launchSmsRoleRequest({ false }, { calls += "legacy" }))
        assertTrue(launchSmsRoleRequest({ throw SecurityException() }, { calls += "legacy" }))
        assertEquals(listOf("legacy", "legacy"), calls)
    }

    @Test fun unavailableRoutesReportFailureInsteadOfClaimingLaunch() {
        assertFalse(launchSmsRoleRequest({ throw IllegalStateException() }, { throw SecurityException() }))
    }
}
