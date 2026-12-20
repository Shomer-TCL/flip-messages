package com.shomer.messages.data

import java.util.zip.ZipException
import org.junit.Assert.assertEquals
import org.junit.Test

class RestoreArchiveGraphTest {
    @Test fun acceptsOldArchivesWithUniqueIdsAndNoAttachmentSize() {
        RestoreArchiveGraph.validate(sequenceOf(1L, 2L), sequenceOf(1L to 2L),
            sequenceOf(RestoreArchiveGraph.Part(1L, "legacy.jpg", 0)), { 42L })
    }

    @Test fun acceptsBackupWithoutAttachmentsOrAnyMessages() {
        RestoreArchiveGraph.validate(sequenceOf(5L), emptySequence(), emptySequence(), { null })
    }

    @Test fun rejectsRepeatedOrMissingIdFields() {
        assertEquals(6L, RestoreArchiveGraph.positiveId(null, 6))
        invalid { RestoreArchiveGraph.requiredId(null) }
        invalid { RestoreArchiveGraph.positiveId(1, 2) }
        invalid { RestoreArchiveGraph.positiveId(null, 0) }
    }

    @Test fun rejectsDuplicateIdsAndUnknownOwners() {
        invalid { RestoreArchiveGraph.validate(sequenceOf(1L, 1L), emptySequence(), emptySequence(), { null }) }
        invalid { RestoreArchiveGraph.validate(sequenceOf(1L), sequenceOf(2L to 1L, 2L to 1L), emptySequence(), { null }) }
        invalid { RestoreArchiveGraph.validate(sequenceOf(1L), sequenceOf(2L to 3L), emptySequence(), { null }) }
        invalid { graph(RestoreArchiveGraph.Part(99, "a", 1)) }
    }

    @Test fun rejectsSharedPathsMissingOrTruncatedFilesAndForeignKeys() {
        val part = RestoreArchiveGraph.Part(2, "a", 1)
        invalid { graph(part, part.copy(owner = 3)) }
        invalid { graph(part.copy(key = "../a")) }
        invalid { graph(part.copy(key = "missing")) }
        invalid { graph(part.copy(declaredSize = 2)) }
    }

    private fun graph(vararg parts: RestoreArchiveGraph.Part) =
        RestoreArchiveGraph.validate(sequenceOf(1L), sequenceOf(2L to 1L, 3L to 1L),
            parts.asSequence(), { if (it == "a") 1L else null })

    private fun invalid(block: () -> Unit) {
        try { block(); throw AssertionError("Expected archive rejection") }
        catch (_: ZipException) { }
    }
}
