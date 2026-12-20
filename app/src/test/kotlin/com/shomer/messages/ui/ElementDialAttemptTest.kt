package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ElementDialAttemptTest {
    @Test fun successfulLaunchDoesNotRunRecovery() {
        var launches = 0
        var recoveries = 0
        attemptElementDial({ launches++ }, { recoveries++ })
        assertEquals(1, launches)
        assertEquals(0, recoveries)
    }

    @Test fun declinedLaunchRunsOneRecoveryWithoutRetrying() {
        var launches = 0
        var recoveries = 0
        attemptElementDial({ launches++; throw IllegalStateException("synthetic launch failure") }, { recoveries++ })
        assertEquals(1, launches)
        assertEquals(1, recoveries)
    }

    @Test fun phoneActionRestoresSafeChoicesOnlyAfterFailureInALiveHost() {
        val path = "src/main/kotlin/com/shomer/messages/ui/ElementActions.kt"
        val source = listOf(File(path), File("app/$path")).first { it.isFile }.readText()
        val menu = source.substringAfter("fun show(activity: Activity")
            .substringAfter("ElementType.PHONE ->").substringBefore("ElementType.EMAIL ->")
        assertTrue(menu.contains("Intent.ACTION_DIAL"))
        assertFalse(menu.contains("Intent.ACTION_CALL"))
        val failure = menu.substringAfter("unavailable =").substringBefore("if (onMessageNumber")
        assertTrue(failure.contains("!activity.isFinishing && !activity.isDestroyed && activity.window.decorView.isAttachedToWindow"))
        assertTrue(failure.contains("R.string.element_dial_unavailable"))
        assertTrue(failure.contains("show(activity, e, onMessageNumber)"))
        assertFalse(failure.contains("copy("))
        assertTrue(menu.contains("R.string.act_copy"))
    }
}
