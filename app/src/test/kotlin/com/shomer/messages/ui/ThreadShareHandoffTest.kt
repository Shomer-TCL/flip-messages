package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ThreadShareHandoffTest {
    private fun source(relative: String): String =
        listOf(File("src/main/kotlin/com/shomer/messages/$relative"),
            File("app/src/main/kotlin/com/shomer/messages/$relative")).first { it.isFile }.readText()

    @Test fun privatePayloadAdmissionDoesNotTruncate() {
        val max = ThreadShareHandoff.MAX_TEXT
        ThreadShareHandoff.validateFields("文".repeat(max), 10)
        assertThrows(ThreadShareHandoff.TooLarge::class.java) {
            ThreadShareHandoff.validateFields("文".repeat(max + 1), 1)
        }
        assertThrows(ThreadShareHandoff.TooLarge::class.java) { ThreadShareHandoff.validateFields("x", 11) }
        assertThrows(ThreadShareHandoff.Unavailable::class.java) { ThreadShareHandoff.validateFields(" ", 0) }
        ThreadShareHandoff.validateFields("", 1)
    }

    @Test fun launchHandsOnlyTheTokenAndKeepsTheSourceOnFailure() {
        val s = source("ui/ComposeActivity.kt").substringAfter("private fun shareInto(")
            .substringBefore("private fun routeDialerHandoffEarly")
        assertTrue(s.contains("shareToken = share.token"))
        val route = source("ui/ChatNavigation.kt")
        assertTrue(route.contains("putExtra(ThreadShareHandoff.EXTRA_TOKEN, r.shareToken)"))
        assertTrue(route.contains("getStringExtra(EXTRA_TICKET)"))
        assertFalse(s.contains("putStringArrayListExtra"))
        assertFalse(s.contains("EXTRA_TEXT"))
        assertTrue(s.indexOf("ChatNavigation.open(") < s.indexOf("pendingAttachments.clear()"))
        assertTrue(s.contains("ThreadShareHandoff.discard(applicationContext, convoId, share)"))
    }

    @Test fun adoptionAtomicallyConsumesTheTokenOnlyInAnEmptyUnchangedDraft() {
        val s = source("util/Prefs.kt").substringAfter("internal fun adoptThreadShare(")
            .substringBefore("internal fun isThreadShareStaged")
        assertTrue(s.contains("old.generation != generation || old.hasContent"))
        assertTrue(s.contains("sp.getString(key, null) != expected"))
        assertTrue(s.contains("sp.edit().remove(key).putLong("))
        assertTrue(s.contains("if (editor.commit()) next"))
        assertTrue(s.contains("sp.edit().putString(key, expected)"))
        assertTrue(source("ui/ThreadActivity.kt").contains("ThreadShareHandoff.pending(applicationContext, latest, share.token)"))
    }

    @Test fun deferredShareIsReachableWithoutTheLaunchIntent() {
        val s = source("ui/ThreadActivity.kt")
        assertTrue(s.contains("items += getString(R.string.thread_share_pending) to { applySharedContent(c) }"))
        assertTrue(s.contains("setNegativeButton(R.string.thread_share_keep_pending, null)"))
    }
}
