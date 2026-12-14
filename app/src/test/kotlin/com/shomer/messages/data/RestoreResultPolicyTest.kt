package com.shomer.messages.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoreResultPolicyTest {
    @Test fun everyRejectedWriteMakesTheRestoreIncomplete() {
        assertFalse(RestoreResultPolicy.complete(false, 0, 0, false, false))
        assertFalse(RestoreResultPolicy.complete(true, 1, 0, false, false))
        assertFalse(RestoreResultPolicy.complete(true, 0, 1, false, false))
        assertFalse(RestoreResultPolicy.complete(true, 0, 0, true, false))
    }

    @Test fun absentOrProtectedSettingsAndRetainedDraftsAreNotFailures() {
        assertTrue(RestoreResultPolicy.complete(true, 0, 0, false, false))
        assertTrue(RestoreResultPolicy.complete(true, 0, 0, true, true))
    }
}
