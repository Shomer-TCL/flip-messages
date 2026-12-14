package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecycleBinWiringTest {
    private fun source(path: String) = listOf(
        File("src/main/kotlin/com/shomer/messages/$path"),
        File("app/src/main/kotlin/com/shomer/messages/$path")
    ).first { it.isFile }.readText()

    @Test fun focusAndMenuAreBoundToTheDisplayedRowNotItsOldPosition() {
        val bin = source("ui/settings/Settings.kt").substringAfter("class RecycleBinActivity")
            .substringBefore("class HiddenConversationsActivity")
        assertFalse("items[pos]" in bin)
        assertTrue("setHasStableIds(true)" in bin)
        assertTrue("setOnClickListener { onClick(bound) }" in bin)
        assertTrue("repo.db.messages().byId(bound.row.id)" in bin)
        assertTrue("current?.deletedAt != bound.row.deletedAt" in bin)
        assertTrue("bin_delete_exact_confirm, bound.label, bound.subtitle" in bin)
        assertTrue("expectedDeletedAt = bound.row.deletedAt" in bin)
    }

    @Test fun emptyBinUsesTheConfirmedSnapshotAndDeleteRechecksItsEpochUnderLock() {
        val bin = source("ui/settings/Settings.kt").substringAfter("class RecycleBinActivity")
            .substringBefore("class HiddenConversationsActivity")
        assertTrue("val confirmedRows = items.toList()" in bin)
        assertTrue("confirmedRows.forEach" in bin)
        assertTrue("expectedDeletedAt = it.deletedAt" in bin)
        val delete = source("data/Repo.kt").substringAfter("suspend fun hardDeleteMessage(")
            .substringBefore("fun cleanRecycleBin")
        assertTrue(delete.indexOf("attachmentStorageMutex.withLock") >= 0)
        assertTrue(delete.indexOf("db.withTransaction") > delete.indexOf("attachmentStorageMutex.withLock"))
        assertTrue(delete.indexOf("deletedAt != expectedDeletedAt") > delete.indexOf("db.withTransaction"))
        assertTrue(delete.indexOf("db.messages().hardDelete(messageId)") > delete.indexOf("deletedAt != expectedDeletedAt"))
    }
}
