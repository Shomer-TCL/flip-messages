package com.shomer.messages.data

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PhoneImportOutcomeTest {
    @Test fun aStoreFailureDoesNotSatisfyFullImport() = runBlocking {
        val sms = scanPhoneStore { error("cursor unplugged") }
        val mms = scanPhoneStore { }
        assertTrue(mms)
        assertFalse(sms)
        val incomplete = PhoneImportResult(sms, mms)
        assertFalse(incomplete.complete)
        assertTrue(runCatching { incomplete.requireComplete() }.isFailure)
        assertTrue(PhoneImportResult(true, true).requireComplete().complete)
    }

    @Test fun cancellationIsNotReportedAsAProviderFailure() = runBlocking {
        val marker = CancellationException("stopped")
        try {
            scanPhoneStore { throw marker }
            fail("Import consumed cancellation")
        } catch (e: CancellationException) {
            assertSame(marker, e)
        }
    }

    @Test fun onlyConfirmedFullImportClearsRecoveryFlags() {
        val import = source("util/PhoneImport.kt")
        val successBlock = import.substringAfter("if (result.complete) {").substringBefore("} else")
        assertTrue(successBlock.contains("prefs.importDone = true"))
        assertTrue(successBlock.contains("prefs.dbRebuilt = false"))
        assertEquals(1, Regex("dbRebuilt = false").findAll(import).count())
        assertTrue(import.contains("cancelled = true"))
        val repo = source("data/Repo.kt")
        assertTrue(repo.contains("val smsComplete = scanPhoneStore"))
        assertTrue(repo.contains("val mmsComplete = scanPhoneStore"))
    }

    private fun source(name: String): String {
        val rel = "src/main/kotlin/com/shomer/messages/$name"
        val local = File(rel)
        return if (local.isFile) local.readText() else File("app", rel).readText()
    }
}
