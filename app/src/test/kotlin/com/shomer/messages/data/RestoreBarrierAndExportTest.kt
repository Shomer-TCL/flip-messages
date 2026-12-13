package com.shomer.messages.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test

class RestoreBarrierAndExportTest {
    @Test fun waitsForOldObserverAndRetentionThenKeepsQueuedObserverOutUntilMetadata() = runBlocking {
        val gate = RestoreInterlock()
        val priorSync = CompletableDeferred<Unit>()
        val priorDelete = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val finishMetadata = CompletableDeferred<Unit>()
        val queuedObserver = CompletableDeferred<Unit>()
        val observer = launch(start = CoroutineStart.UNDISPATCHED) { gate.sync.withLock { priorSync.await() } }
        val retention = launch(start = CoroutineStart.UNDISPATCHED) { gate.retain(Unit) { priorDelete.await() } }
        val token = Any()
        val restore = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.begin(token)
            try {
                gate.requireOwner(token)
                started.complete(Unit)
                finishMetadata.await()
            } finally { gate.end(token) }
        }
        assertFalse(started.isCompleted)
        priorSync.complete(Unit)
        observer.join()
        assertFalse(started.isCompleted) // existing deletion must drain first
        priorDelete.complete(Unit)
        retention.join()
        started.await()
        val next = launch(start = CoroutineStart.UNDISPATCHED) { gate.sync.withLock { queuedObserver.complete(Unit) } }
        assertFalse(queuedObserver.isCompleted)
        assertEquals("deferred", gate.retain("deferred") { error("must not delete during restore") })
        finishMetadata.complete(Unit)
        restore.join()
        next.join()
        assertTrue(queuedObserver.isCompleted)
        assertEquals("retained", gate.retain("deferred") { "retained" })
    }

    @Test fun cancelledRestoreAdmissionDoesNotLeaveObserverOrRetentionHung() = runBlocking {
        val gate = RestoreInterlock()
        val finish = CompletableDeferred<Unit>()
        val deletion = launch(start = CoroutineStart.UNDISPATCHED) { gate.retain(Unit) { finish.await() } }
        val restore = launch(start = CoroutineStart.UNDISPATCHED) { gate.begin(Any()) }
        assertTrue(gate.restoring)
        restore.cancelAndJoin()
        assertFalse(gate.restoring)
        assertTrue(gate.sync.tryLock())
        gate.sync.unlock()
        finish.complete(Unit)
        deletion.join()
    }

    @Test fun uncompressedZipBytesAreCountedOnWriteAndReadAtExactLimits() {
        val raw = ByteArrayOutputStream()
        val names = listOf("data.json", "parts/one")
        val payload = ByteArray(64) { 37 }
        ZipOutputStream(raw).use { zip ->
            val budget = RestoreBudget(maxBytes = 128, maxEntries = 2, maxRecords = 2)
            for (name in names) {
                budget.record()
                val out = budget.entryOutput(zip, 64)
                zip.putNextEntry(ZipEntry(name))
                out.write(payload, 0, 64)
                zip.closeEntry()
            }
            tooLarge { budget.record() }
            tooLarge { budget.entryOutput(zip, 64) }
        }
        ZipInputStream(ByteArrayInputStream(raw.toByteArray())).use { zip ->
            val reader = RestoreBudget(maxBytes = 128, maxEntries = 2, maxRecords = 2)
            for (name in names) {
                assertEquals(name, zip.nextEntry.name)
                reader.record()
                assertArrayEquals(payload, reader.entry(zip, 64).readBytes())
            }
            assertNull(zip.nextEntry)
        }
    }

    @Test fun oversizedEntryOrAggregateBufferNeverReachesTheZipWriter() {
        val raw = ByteArrayOutputStream()
        val budget = RestoreBudget(maxBytes = 6, maxEntries = 3)
        budget.entryOutput(raw, 4).apply {
            write(byteArrayOf(1, 2, 3))
            tooLarge { write(byteArrayOf(4, 5)) }
            assertEquals(3, raw.size())
            write(4)
        }
        budget.entryOutput(raw, 4).apply {
            tooLarge { write(byteArrayOf(5, 6, 7)) }
            write(byteArrayOf(5, 6))
            tooLarge { write(7) }
        }
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), raw.toByteArray())
    }

    private fun tooLarge(action: () -> Unit) {
        try { action(); fail("expected budget rejection") } catch (_: RestoreTooLarge) { }
    }
}
