package com.shomer.messages.data

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class DatabaseRecoveryWiringTest {
    @Test fun knownMigrationsRemainAndUnsupportedPathsNeverReset() {
        val source = source("data/Db.kt")
        for (old in 2..10) assertTrue(source.contains("MIGRATION_${old}_${old + 1}"))
        assertFalse(source.contains("fallbackToDestructiveMigration"))
        assertTrue(source.contains(".openHelperFactory(PreservingOpenHelperFactory)"))
        val recovery = source("data/DatabaseRecovery.kt")
        assertTrue(recovery.contains(".allowDataLossOnRecovery(false)"))
        assertFalse(recovery.contains("super.onCorruption"))
        assertFalse(recovery.contains("room.onCorruption"))
    }

    @Test fun blockedLauncherDoesNotStartConversationLoad() {
        val main = source("ui/MainActivity.kt")
        assertTrue(main.contains("DatabaseRecovery.ready(this@MainActivity)"))
        assertTrue(main.contains("if (!databaseReady) return"))
        assertTrue(main.contains("showDatabaseRecovery()"))
        assertTrue(source("App.kt").contains("DatabaseRecovery.ready(this@App)"))
    }

    private fun source(name: String): String {
        val rel = "src/main/kotlin/com/shomer/messages/$name"
        val local = File(rel)
        return if (local.isFile) local.readText() else File("app", rel).readText()
    }
}
