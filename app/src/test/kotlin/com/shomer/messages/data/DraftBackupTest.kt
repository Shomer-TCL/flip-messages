package com.shomer.messages.data

import com.shomer.messages.ui.DraftPrompt
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DraftBackupTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = "16d099c3-bea2-4e5f-a2ed-b2a19ea30f0a"

    @Test fun onlyOpaqueFileKeysCanBeReadFromTheArchive() {
        assertTrue(DraftBackup.validKey(key))
        for (corrupt in listOf("../foo", "/absolute", ".", "..", "example.txt", "*",
            "nested/$key", "$key/../escape", key.uppercase())) {
            assertFalse(corrupt, DraftBackup.validKey(corrupt))
        }
    }

    @Test fun attachmentOnlySnapshotIsNotAnEmptyDraftAndMissingBytesAreDetected() {
        val path = File(temp.root, key)
        val draft = DraftBackup.Snapshot(attachments =
            listOf(DraftBackup.Attachment(key, "image/png", "sample.png", 3L)))
        assertTrue(draft.hasContent)
        assertFalse(DraftBackup.stagedFilesPresent(draft, temp.root))
        path.writeBytes(byteArrayOf(1, 2))
        assertFalse(DraftBackup.stagedFilesPresent(draft, temp.root))
        path.writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(DraftBackup.stagedFilesPresent(draft, temp.root))
    }

    @Test fun exportFlunksRatherThanWritingPartialOrExtraAttachmentBytes() {
        val path = temp.newFile()
        val bytes = byteArrayOf(0, -1, 7)
        path.writeBytes(bytes)
        val out = ByteArrayOutputStream()
        DraftBackup.writeFile(path, out, 3)
        assertArrayEquals(bytes, out.toByteArray())
        for (badCount in listOf(2L, 4L)) {
            try {
                DraftBackup.writeFile(path, ByteArrayOutputStream(), badCount)
                fail("Accepted a source whose length changed")
            } catch (_: DraftBackup.Incomplete) {}
        }
    }

    @Test fun archiveCanDetectDraftAttachmentsNormalComposerWouldDrop() {
        val inaccessible = Triple(File(temp.root, "missing").absolutePath, "audio/ogg", "sample.ogg")
        val encoded = DraftPrompt.encode(listOf(inaccessible))
        assertEquals(emptyList<Triple<String, String, String>>(), DraftPrompt.decode(encoded))
        assertEquals(listOf(inaccessible), DraftPrompt.references(encoded))
        try {
            DraftPrompt.references("broken")
            fail("Malformed persisted attachment silently discarded")
        } catch (_: DraftBackup.Incomplete) {}
    }
}
