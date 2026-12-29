package com.shomer.messages.ui

import com.shomer.messages.data.ComposeNoteSource
import com.shomer.messages.ui.ComposeAdmissionJournal.*
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ComposeScheduleAndNotesAdmissionTest {
    private class StoreSwap : Store {
        var entries: List<Entry> = emptyList()
        override fun read() = entries
        override fun replace(entries: List<Entry>) { this.entries = entries }
    }

    private val owner = Owner(Kind.DRAFT, 31)
    private val attempt = Entry(owner, "a".repeat(32), "b".repeat(32), listOf("part_1.jpg"), destination = 8)

    private fun journal() = ComposeAdmissionJournal(StoreSwap(), Any()).apply {
        assertTrue(prepare(attempt) { true })
    }

    @Test fun unarmedExpiryIsRejectedButAlarmOrRoomFailureAfterArmStaysUnknown() = runBlocking {
        for (afterArm in listOf(false, true)) {
            val journal = journal()
            val worker = ComposeCarrierAdmission(journal)
            val result = worker.submit(owner, attempt.token, 8) { evidence ->
                if (afterArm) {
                    evidence.started = true
                    throw IOException("alarm registration or transaction failed")
                }
                null // expired while waiting for Room before arming
            }
            assertEquals(if (afterArm) ComposeCarrierAdmission.Outcome.Unknown
                else ComposeCarrierAdmission.Outcome.Rejected, result)
            assertFalse(journal.ifUnownedPart("part_1.jpg") { fail("discarded retained input"); true })
            assertEquals(result, worker.status(owner, attempt.token))
            assertEquals(result, worker.submit(owner, attempt.token, 8) { fail("automatic retry"); null })
        }
    }

    @Test fun acceptanceRequiresExplicitEvidenceAfterBothLocalEffects() = runBlocking {
        val journal = journal()
        val worker = ComposeCarrierAdmission(journal)
        var savedRow = false
        var registeredAlarm = false
        val result = worker.submit(owner, attempt.token, 8) { evidence ->
            evidence.started = true
            savedRow = true
            assertEquals(ComposeCarrierAdmission.Outcome.Unknown, worker.status(owner, attempt.token))
            registeredAlarm = true
            assertEquals(ComposeCarrierAdmission.Outcome.Unknown, worker.status(owner, attempt.token))
            evidence.acceptedId = 41
            41L
        }
        assertTrue(savedRow && registeredAlarm)
        assertEquals(ComposeCarrierAdmission.Outcome.Accepted(Receipt(8, 41)), result)
    }

    @Test fun notesArchiveCopiesExactBytesWithoutMovingOrDeletingOriginals() {
        val temp = Files.createTempDirectory("note-compose").toFile()
        try {
            val root = File(temp, "parts").apply { mkdir() }
            val source = File(root, "attachment.txt").apply { writeText("ordinary test note attachment") }
            val archive = File(temp, "archive.part")
            assertEquals(source, ComposeNoteSource.directPart(root, source.absolutePath))
            ComposeNoteSource.copy(source, archive)
            assertArrayEquals(source.readBytes(), archive.readBytes())
            assertTrue(source.isFile)
            assertNull(ComposeNoteSource.directPart(root, File(root, "missing.txt").absolutePath))
            assertNull(ComposeNoteSource.directPart(root, archive.absolutePath))
            val nested = File(root, "nested").apply { mkdir() }
            val wrong = File(nested, "attachment.txt").apply { writeText("not a direct part") }
            assertNull(ComposeNoteSource.directPart(root, wrong.absolutePath))
            assertTrue(runCatching { ComposeNoteSource.copy(source, source) }.isFailure)
            assertEquals("ordinary test note attachment", source.readText())
        } finally { temp.deleteRecursively() }
    }

    @Test fun actualScheduleWriteArmsBeforeInsertAndOnlyAcknowledgesAfterAlarmAndRoomCommit() {
        val repo = source("data/Repo.kt")
        val schedule = repo.substringAfter("private suspend fun scheduleMessageInternal(")
            .substringBefore("suspend fun cancelScheduled(")
        val policy = schedule.indexOf("val committed = chatFilterMutex.withLock")
        val room = schedule.indexOf("db.withTransaction", policy)
        assertTrue(policy >= 0 && policy < room)
        val arm = schedule.indexOf("evidence?.started = true")
        val insert = schedule.indexOf("db.messages().insert(msg)")
        val alarm = schedule.indexOf("setAlarm(inserted, sendAt)")
        val receipt = schedule.indexOf("evidence?.acceptedId = committed")
        assertTrue(room >= 0 && room < arm && arm < insert && insert < alarm && alarm < receipt)
        assertTrue(schedule.contains("armedId?.let { runCatching { cancelAlarm(it) } }"))
        assertTrue(schedule.indexOf("sendAt <= System.currentTimeMillis()", room) in room until arm)
        assertTrue(schedule.indexOf("!current.matchesThreadRoute(threadRoute)", room) in room until arm)
        assertTrue(schedule.indexOf("!allowOutgoingOrExplain(current, addresses, line)", room) in room until arm)
    }

    @Test fun actualComposeNotesUsesAllOrNothingRowAndNeverConsumesJournalOriginals() {
        val notes = source("data/NotesChat.kt").substringAfter("internal suspend fun saveFromCompose(")
            .substringBefore("private suspend fun insertNote(")
        assertTrue(notes.indexOf("ComposeNoteSource.copy(src, copy)") in 0 until notes.indexOf("db.withTransaction"))
        assertTrue(notes.indexOf("evidence.started = true") in 0 until notes.indexOf("insertNote("))
        assertTrue(notes.indexOf("insertNote(") in 0 until notes.indexOf("evidence.acceptedId = id"))
        assertTrue(notes.contains("requireAll = true"))
        assertTrue(notes.contains("if (!evidence.started) kept.forEach"))
        assertFalse(notes.contains("src.delete"))
        assertFalse(notes.contains("src.renameTo"))
        assertFalse(notes.contains("saveForwardNote"))
    }

    private fun source(relative: String): String {
        val path = "src/main/kotlin/com/shomer/messages/$relative"
        return File(path).takeIf { it.isFile }?.readText() ?: File("app", path).readText()
    }
}
