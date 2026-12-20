package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ComposeLinkedRecoveryLifetimeTest {
    @Test fun linkedCustodyDoesNotExpireButOrdinaryShareStillDoes() {
        val day = 24 * 60 * 60 * 1000L
        val now = 4 * day
        assertFalse(ExternalShareSnapshot.expiredAt(true, day, now))
        assertTrue(ExternalShareSnapshot.expiredAt(false, day, now))
        assertTrue(ExternalShareSnapshot.expiredAt(false, now - day, now))
        assertFalse(ExternalShareSnapshot.expiredAt(false, now - day + 1, now))
    }

    private fun source(file: String) = listOf(File("src/main/kotlin/com/shomer/messages/ui/$file"),
        File("app/src/main/kotlin/com/shomer/messages/ui/$file")).first { it.isFile }.readText()

    @Test fun exactRecoveryOwnsPartsWithoutExpiryAndOrdinaryDiscardCannotEraseIt() {
        val store = source("ExternalShareSnapshot.kt")
        val read = store.substringAfter("fun readOwned(").substringBefore("private fun retired(")
        assertTrue(read.contains("2 -> atom.openRead().use"))
        val guard = store.substringAfter("fun ifNoLinkedReference(").substringBefore("fun prune(")
        assertTrue(guard.contains("canonicalFile == source"))
        assertFalse(guard.contains("expiredAt"))
        val discard = store.substringAfter("fun discard(").substringBefore("fun retireResolved(")
        assertTrue(discard.contains("format(atom) == 1"))
        val retirement = store.substringAfter("fun retireResolved(").substringBefore("fun ifNoLinkedReference(")
        assertTrue(retirement.contains("file(c, token)"))
        assertTrue(retirement.contains("writeInt(RETIRED)"))
        assertTrue(store.substringAfter("fun prune(").contains("expiredAt(version == 2"))
    }

    @Test fun fullOrUnwritableSuccessorCannotReleaseOldCustody() {
        val store = source("ExternalShareSnapshot.kt")
        assertTrue(store.contains("tokens.count { format(file(c, it)) == 2 } >= MAX_LINKED_RECOVERIES"))
        val activity = source("ComposeActivity.kt")
        val thaw = activity.substringAfter("private suspend fun thawRejectedAsDetached(")
            .substringBefore("private fun enterLinkedDetachedEditor(")
        val link = thaw.indexOf("if (!ExternalShareSnapshot.establishRejectedLink")
        val failClosed = thaw.indexOf("return@withContext null", link)
        val settle = thaw.indexOf("ComposeAdmissionDisposition(admissionJournal).settle")
        assertTrue(link >= 0 && failClosed > link && settle > failClosed)
    }
}
