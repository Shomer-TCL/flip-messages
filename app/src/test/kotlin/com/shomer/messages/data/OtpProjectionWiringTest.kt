package com.shomer.messages.data

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class OtpProjectionWiringTest {
    @Test fun legacyPassMigrationFailsClosedAndKeepsOriginalBody() {
        val db = source("data/Db.kt")
        assertTrue(db.contains("version = 15"))
        assertTrue(db.contains("MIGRATION_13_14"))
        val migration = db.substringAfter("private val MIGRATION_13_14").substringBefore("internal val MIGRATION_14_15")
        assertTrue(migration.contains("ADD COLUMN filterCode TEXT NOT NULL DEFAULT ''"))
        assertTrue(migration.contains("SET filterPass=0,filterCode=''"))
        assertFalse(migration.contains("SET body="))
        assertFalse(migration.contains("DELETE FROM messages"))
    }

    @Test fun userReadSurfacesUseProjectedData() {
        val thread = source("ui/ThreadActivity.kt")
        assertTrue(source("ui/ThreadSnapshotReader.kt").contains("visibleByMessages(ids)"))
        assertTrue(thread.contains("ThreadSnapshotReader.read("))
        assertTrue(thread.contains("visibleById(row.msg.convoId, row.msg.id)"))
        assertTrue(source("ui/ForwardQueueModel.kt").contains("visibleById(sourceId, job.messageId)"))
        assertTrue(source("notify/Notify.kt").contains("visibleById(convo.id, msg.id)"))
        assertTrue(source("util/Reminders.kt").contains("visibleById(r.convoId, r.messageId)"))
        assertTrue(source("ui/SimMessagesActivity.kt").contains("visibleSimText(row.address, row.body)"))
    }

    private fun source(name: String): String {
        val rel = "src/main/kotlin/com/shomer/messages/$name"
        val local = File(rel)
        return if (local.isFile) local.readText() else File("app", rel).readText()
    }
}
