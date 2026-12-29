package com.shomer.messages.data

import com.shomer.messages.data.NativeCopyDeletion.Locator
import com.shomer.messages.data.NativeCopyDeletion.Proof
import kotlinx.coroutines.runBlocking
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class NativeCopyDeletionTest {
    private fun sms(id: Long, date: String = "100") = ProviderMessageIdentity.Snapshot(id, false,
        mapOf("date" to date, "date_sent" to null, "address" to "synthetic",
            "body" to "fixture", "type" to "2", "sub_id" to "3"))
    private fun proof(row: ProviderMessageIdentity.Snapshot) = Proof(Locator(row.isMms, row.id), row.fingerprint)

    @Test fun actualHardDeleteAndRetentionCannotDropAnUnresolvedProviderLedger() {
        val path = "src/main/kotlin/com/shomer/messages/data/Repo.kt"
        val repo = listOf(File(path), File("app/$path")).first { it.isFile }.readText()
        val hard = repo.substringAfter("suspend fun hardDeleteMessage(").substringBefore("/** Auto-empty:")
        assertTrue(hard.indexOf("!deleteFromTelephony(row") in 0 until hard.indexOf("db.messages().hardDelete"))
        val trim = repo.substringAfter("private suspend fun trimCompletedHistory(").substringBefore("private fun senderNameOf(")
        assertTrue(trim.indexOf("!deleteFromTelephony(current)") in 0 until trim.indexOf("messages.hardDelete"))
        val register = repo.substringAfter("internal suspend fun registerDispatch(").substringBefore("internal suspend fun lookupDispatch")
        val revoked = register.substringAfter("if (m.deletedAt != null").substringBefore("sent = DispatchPolicy.pending")
        assertTrue(revoked.contains("providerFingerprint = snapshot.fingerprint"))
        assertTrue(revoked.contains("return@withTransaction false"))
        assertFalse(revoked.contains("linkProvider"))
    }

    @Test fun reusedOrUnreadableCopyPreflightPreventsAnyDelete() = runBlocking {
        val primary = sms(11)
        val historical = sms(12)
        val claims = listOf(proof(primary), proof(historical))
        var deleted = 0
        assertFalse(NativeCopyDeletion.complete(claims, true,
            read = { if (it.id == 11L) primary else sms(12, date = "101") },
            delete = { deleted++; true }))
        assertFalse(NativeCopyDeletion.complete(claims, true,
            read = { if (it.id == 11L) primary else error("unreadable") },
            delete = { deleted++; true }))
        assertEquals(0, deleted)
    }

    @Test fun partialDeleteKeepsLedgerUntilAllCopiesAreGoneAndNoReusedIdIsTouched() = runBlocking {
        val primary = sms(11)
        val historical = sms(12)
        val claims = listOf(proof(primary), proof(historical), proof(primary))
        val rows = mutableMapOf(primary.id to primary, historical.id to historical)
        var blocked = true
        val deletes = ArrayList<Long>()
        var failures = 0
        suspend fun complete() = NativeCopyDeletion.complete(claims, true,
            read = { rows[it.id] },
            delete = { row ->
                deletes += row.id
                if (blocked && row.id == historical.id) false else rows.remove(row.id) == row
            }, onOwnedFailure = { failures++ })
        assertFalse(complete())
        assertEquals(listOf(11L, 12L), deletes)
        assertEquals(1, failures)
        blocked = false
        assertTrue(complete())
        assertEquals(listOf(11L, 12L, 12L), deletes)
        assertTrue(rows.isEmpty())
    }

    @Test fun absenceIsSafeButAutomaticBinExpiryDoesNotDeleteAnIntentionallyKeptCopy() = runBlocking {
        val row = sms(11)
        var deletes = 0
        assertTrue(NativeCopyDeletion.complete(listOf(proof(row)), true, false,
            read = { null }, delete = { deletes++; true }))
        assertFalse(NativeCopyDeletion.complete(listOf(proof(row)), true, false,
            read = { row }, delete = { deletes++; true }))
        assertEquals(0, deletes)
        assertFalse(NativeCopyDeletion.complete(listOf(proof(row), Proof(Locator(false, 11), sms(11, "200").fingerprint)),
            true, read = { row }, delete = { deletes++; true }))
        assertEquals(0, deletes)
    }
}
