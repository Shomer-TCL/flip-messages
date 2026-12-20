package com.shomer.messages.ui

import androidx.annotation.WorkerThread
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Private sidecar: survives Activity and process death without changing the user's
 * message database. ARMED is deliberately unresolved on recovery: the process
 * might have died after the Room write or after handing the send to Android.
 */
internal class ForwardLedger(context: Context) : SQLiteOpenHelper(
    context.applicationContext, "forward_results.db", null, 1, { /* preserve corruption */ }
) {
    data class Entry(
        val job: ForwardJob,
        val sourceHash: String,
        val targetHash: String,
        val state: ForwardJournalState = ForwardJournalState.NEW,
        val acceptedId: Long? = null,
    )
    data class Batch(val id: String, val sourceId: Long, val sourceHash: String, val entries: List<Entry>)

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE batches (id TEXT PRIMARY KEY, source INTEGER UNIQUE NOT NULL, fingerprint TEXT NOT NULL)")
        db.execSQL("""CREATE TABLE entries (batch TEXT NOT NULL REFERENCES batches(id) ON DELETE CASCADE,
            position INTEGER NOT NULL, target INTEGER NOT NULL, message INTEGER NOT NULL,
            source_hash TEXT NOT NULL, target_hash TEXT NOT NULL, state TEXT NOT NULL, accepted INTEGER,
            PRIMARY KEY (batch, target, message))""")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Unsupported forwarding ledger version")
    }

    @WorkerThread
    fun create(batch: Batch) {
        require(batch.entries.size in 1..2000)
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertOrThrow("batches", null, ContentValues().apply {
                put("id", batch.id); put("source", batch.sourceId); put("fingerprint", batch.sourceHash)
            })
            batch.entries.forEachIndexed { index, e ->
                db.insertOrThrow("entries", null, ContentValues().apply {
                    put("batch", batch.id); put("position", index); put("target", e.job.chatId)
                    put("message", e.job.messageId); put("source_hash", e.sourceHash)
                    put("target_hash", e.targetHash); put("state", ForwardJournalState.NEW.name)
                })
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    @WorkerThread
    fun load(sourceId: Long): Batch? {
        val db = readableDatabase
        val pair = db.rawQuery("SELECT id, fingerprint FROM batches WHERE source = ?",
            arrayOf(sourceId.toString())).use { if (it.moveToFirst()) it.getString(0) to it.getString(1) else null }
            ?: return null
        val entries = db.rawQuery("""SELECT target, message, source_hash, target_hash, state, accepted
            FROM entries WHERE batch = ? ORDER BY position""", arrayOf(pair.first)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(Entry(ForwardJob(cursor.getLong(0), cursor.getLong(1)), cursor.getString(2),
                        cursor.getString(3), ForwardJournalState.valueOf(cursor.getString(4)),
                        if (cursor.isNull(5)) null else cursor.getLong(5)))
                }
            }
        }
        return Batch(pair.first, sourceId, pair.second, entries)
    }

    @WorkerThread
    fun arm(batch: Batch, entry: Entry): Boolean =
        entry.state.mayRetry && update(batch, entry, entry.state, ForwardJournalState.ARMED, null)

    @WorkerThread
    fun record(batch: Batch, entry: Entry, value: ForwardResult) {
        val state = if (value.queuedId != null) ForwardJournalState.ACCEPTED
            else when (value.rejection) {
                ForwardRejection.UNAVAILABLE -> ForwardJournalState.UNAVAILABLE
                ForwardRejection.ATTACHMENT_LIMIT -> ForwardJournalState.ATTACHMENT_LIMIT
                ForwardRejection.NOT_QUEUED -> ForwardJournalState.REJECTED
                else -> ForwardJournalState.UNKNOWN
            }
        // The early Room write callback can already have recorded acceptance. Never downgrade it.
        // Validation or staging can fail before the explicit armed transition.
        if (!update(batch, entry, ForwardJournalState.ARMED, state, value.queuedId) &&
            entry.state.mayRetry && value.queuedId == null
        ) update(batch, entry, entry.state, state, null)
    }

    private fun update(batch: Batch, entry: Entry, before: ForwardJournalState, after: ForwardJournalState,
                       accepted: Long?): Boolean =
        writableDatabase.update("entries", ContentValues().apply {
            put("state", after.name)
            if (accepted != null) put("accepted", accepted) else putNull("accepted")
        }, "batch = ? AND target = ? AND message = ? AND state = ?",
            arrayOf(batch.id, entry.job.chatId.toString(), entry.job.messageId.toString(), before.name)) == 1

    @WorkerThread
    fun dismiss(batch: Batch) {
        writableDatabase.delete("batches", "id = ? AND source = ?", arrayOf(batch.id, batch.sourceId.toString()))
    }
}
