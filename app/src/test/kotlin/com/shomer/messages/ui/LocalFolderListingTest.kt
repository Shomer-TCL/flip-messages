package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalFolderListingTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun rootShowsFoldersThenOnlyMatchingFileTypesInExistingOrder() {
        val root = temporary.newFolder("downloads")
        val first = File(root, "Alpha").apply { mkdir() }
        val second = File(root, "zeta").apply { mkdir() }
        File(root, ".hidden").mkdir()
        val older = File(root, "01.zip").apply { writeText("test") }
        val newer = File(root, "02.ZIP").apply { writeText("test") }
        File(root, "skip.txt").writeText("test")
        val listing = listLocalFolder(root, root, listOf(".zip"), confined = true)
        assertTrue(listing.readable)
        assertNull(listing.parent)
        assertEquals(listOf(first, second), listing.directories)
        assertEquals(listOf(newer, older), listing.files)
    }

    @Test fun allFilesPickerIncludesDocumentsAndUnknownExtensionsButNotHiddenFiles() {
        val root = temporary.newFolder("files")
        val files = listOf("receipt.pdf", "notes.txt", "archive.zip", "unknown")
            .map { File(root, it).apply { writeText("synthetic") } }
        File(root, ".hidden.pdf").writeText("hidden")
        assertEquals(files.toSet(), listLocalFolder(root, root, emptyList(), true).files.toSet())
    }

    @Test fun aConfinedChildCanGoUpButAnotherDirectoryCannotBeOpened() {
        val root = temporary.newFolder("backups")
        val child = File(root, "child").apply { mkdir() }
        val sibling = temporary.newFolder("other")
        File(sibling, "test.zip").writeText("synthetic")
        val inside = listLocalFolder(root, child, listOf(".zip"), confined = true)
        assertEquals(root, inside.parent)
        assertTrue(inside.readable)
        val outside = listLocalFolder(root, sibling, listOf(".zip"), confined = true)
        assertFalse(outside.readable)
        assertNull(outside.parent)
        assertTrue(outside.files.isEmpty())
    }

    @Test fun unmountedDirectoryIsDistinguishedFromAnEmptyFolder() {
        val root = temporary.newFolder("backups")
        val empty = File(root, "empty").apply { mkdir() }
        val unavailable = File(root, "unavailable")
        assertTrue(listLocalFolder(root, empty, listOf(".zip"), true).readable)
        val missing = listLocalFolder(root, unavailable, listOf(".zip"), true)
        assertFalse(missing.readable)
        assertEquals(root, missing.parent)
    }

    @Test fun canceledEnumerationDoesNotReturnPartialRows() {
        val root = temporary.newFolder("downloads")
        File(root, "one.zip").writeText("synthetic")
        var checks = 0
        val stopped = runCatching {
            listLocalFolder(root, root, listOf(".zip"), confined = true) {
                if (++checks == 2) throw InterruptedException("load canceled")
            }
        }
        assertTrue(stopped.exceptionOrNull() is InterruptedException)
    }
}
