package com.shomer.messages.data

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Retain the database, WAL, and private files even if this build cannot open them. */
internal object PreservingOpenHelperFactory : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val room = configuration.callback
        val callback = object : SupportSQLiteOpenHelper.Callback(room.version) {
            override fun onConfigure(db: SupportSQLiteDatabase) = room.onConfigure(db)
            override fun onCreate(db: SupportSQLiteDatabase) = room.onCreate(db)
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                room.onUpgrade(db, oldVersion, newVersion)
            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                room.onDowngrade(db, oldVersion, newVersion)
            override fun onOpen(db: SupportSQLiteDatabase) = room.onOpen(db)
            override fun onCorruption(db: SupportSQLiteDatabase) {
                // SupportSQLiteOpenHelper.Callback's default handler deletes the DB.
                // Surface a storage error instead, preserving files for recovery.
                throw android.database.sqlite.SQLiteDatabaseCorruptException("Messages database needs recovery")
            }
        }
        return FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
                .name(configuration.name)
                .noBackupDirectory(configuration.useNoBackupDirectory)
                .allowDataLossOnRecovery(false)
                .callback(callback)
                .build()
        )
    }
}

internal object DatabaseRecovery {
    private val admission = Mutex()
    @Volatile private var open = false
    @Volatile var failed = false
        private set

    suspend fun ready(context: Context): Boolean = withContext(Dispatchers.IO) {
        admission.withLock {
            if (open) return@withLock true
            try {
                AppDb.get(context).openHelper.writableDatabase
                // Upgrade or process restart must finish the authoritative
                // projection before an Activity can expose previous raw rows.
                Repo.get(context).applyChatFilter()
                open = true
                failed = false
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
                false
            }
        }
    }

    fun isOpenError(error: Throwable): Boolean =
        error is android.database.sqlite.SQLiteDatabaseCorruptException ||
            error is android.database.sqlite.SQLiteCantOpenDatabaseException ||
            error is IllegalStateException && (
                error.message?.contains("migration from", ignoreCase = true) == true ||
                error.message?.contains("cannot verify the data integrity", ignoreCase = true) == true
            )
}
