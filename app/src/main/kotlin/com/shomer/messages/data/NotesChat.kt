package com.shomer.messages.data

import android.content.Context
import androidx.room.withTransaction
import com.shomer.messages.R
import com.shomer.messages.util.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * "Note to self" — a private notes chat that sends NOTHING.
 *
 * - One conversation with the reserved key [KEY] (never a phone number, so
 *   no incoming SMS/MMS and no own-number pairing can ever land in it).
 * - Send only stores the text in the app's own database with status
 *   [MsgStatus.NOTE] (no "Sent" label, never retried, never written to the
 *   system SMS store). Notes are saved as read: no notification, no badge.
 * - Settings > Messages > "Notes chat" switch (key "notes_chat", default OFF).
 *   Off hides the chat everywhere; the notes stay in the database.
 * - Attachments (pictures, video, audio, files, contacts) are kept too, in
 *   their own folder parts/notes/ (inside the shared "parts" FileProvider
 *   path, so Open with / Save work; the "wipe parts" steps skip folders).
 *   Never sent, never shrunk, no MMS size limit.
 * - Kept through backup / restore and "re-import all" (see BackupHelper and
 *   Repo.reimportAll).
 */
object NotesChat {
    const val KEY = "dsms:notes"

    fun isNotes(c: ConversationEntity?): Boolean = c?.convoKey == KEY

    fun enabled(context: Context): Boolean = Prefs.get(context).notesEnabled

    /** The notes chat, created on first use. */
    suspend fun ensure(context: Context, db: AppDb): ConversationEntity {
        db.conversations().byKey(KEY)?.let { return it }
        val c = ConversationEntity(
            convoKey = KEY, addresses = KEY,
            customName = context.getString(R.string.notes_chat_name),
            // an empty notes chat sorts by when it was switched on
            snippetDate = System.currentTimeMillis()
        )
        val id = db.conversations().insert(c)
        return if (id > 0) c.copy(id = id) else db.conversations().byKey(KEY)!!
    }

    /** One attachment to keep with a note. [inPlace]: the file is already in
     *  the notes folder and is used as it is. */
    data class NotePart(
        val mime: String, val name: String, val file: java.io.File,
        val inPlace: Boolean = false, val width: Int = 0, val height: Int = 0,
        val expectedSize: Long = 0
    )
    data class NoteIn(val msg: MessageEntity, val parts: List<NotePart>)

    fun notesDir(context: Context): java.io.File =
        java.io.File(context.filesDir, "parts/notes").apply { mkdirs() }

    /** A new file name in the notes folder that can't clash with MMS files
     *  (backups store parts by file name). */
    private fun newNoteFile(context: Context, name: String): java.io.File {
        val dir = notesDir(context)
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").takeLast(60).ifBlank { "file" }
        var n = 0
        var f: java.io.File
        do {
            f = java.io.File(dir, "note-${System.currentTimeMillis()}-$n-$safe"); n++
        } while (f.exists())
        return f
    }

    /** Move [src] into the notes folder when it is a loose file of ours (a
     *  fresh pick / recording / restore temp file that nothing else uses),
     *  otherwise copy it. Returns null when it can't be read. */
    private suspend fun adopt(context: Context, db: AppDb, src: java.io.File, name: String,
                              mayMove: Boolean, unique: Boolean = false): java.io.File? {
        if (!src.isFile || !src.canRead()) return null
        val dest = if (unique) java.io.File.createTempFile("note-", ".part", notesDir(context))
            else newNoteFile(context, name)
        if (mayMove && src.renameTo(dest)) return dest
        return try {
            src.inputStream().use { i -> dest.outputStream().use { o -> i.copyTo(o, 64 * 1024) } }
            dest
        } catch (_: Exception) { runCatching { dest.delete() }; null }
            catch (_: OutOfMemoryError) { runCatching { dest.delete() }; null }
    }

    private suspend fun ownLooseFile(context: Context, db: AppDb, f: java.io.File): Boolean {
        val parts = java.io.File(context.filesDir, "parts").canonicalPath
        val cache = context.cacheDir.canonicalPath
        val parent = f.canonicalFile.parentFile?.path ?: return false
        if (parent != parts && !parent.startsWith(cache)) return false
        return db.parts().countByPath(f.path) == 0 && db.parts().countByPath(f.absolutePath) == 0
    }

    /** Store one note (text and/or attachments) locally. Nothing is sent.
     *  Returns the message id, or null when there was nothing to keep. */
    internal suspend fun save(
        context: Context, db: AppDb, convoId: Long, text: String,
        attachments: List<Triple<String, String, String>> = emptyList(),
        date: Long = System.currentTimeMillis(), forwardEvidence: ForwardWriteEvidence? = null
    ): Long? {
        val requireAllAttachments = forwardEvidence != null
        val kept = ArrayList<NotePart>()
        var committed = false
        var uncertain = false
        try {
            for ((path, mime, name) in attachments) {
                val src = java.io.File(path)
                // A forward's incoming staging files remain owned by the caller until
                // commit; copy instead of moving them so rollback is unambiguous.
                val f = adopt(context, db, src, name, !requireAllAttachments && ownLooseFile(context, db, src),
                    unique = requireAllAttachments)
                if (f == null) {
                    if (requireAllAttachments) return null
                    continue
                }
                kept.add(NotePart(mime, name, f, inPlace = true))
            }
            if (text.isBlank() && kept.isEmpty()) return null
            val msg = MessageEntity(convoId = convoId, address = "", body = text, date = date,
                isMine = true, status = MsgStatus.NOTE, read = true)
            val id = if (forwardEvidence != null) {
                if (kept.any { !it.file.isFile }) return null
                forwardEvidence.started = true
                db.withTransaction { insertNote(context, db, convoId, msg, kept) }
            } else insertNote(context, db, convoId, msg, kept)
            committed = id != null
            forwardEvidence?.acceptedId = id
            if (committed && requireAllAttachments) {
                // Strict mode is only used for forward-owned temporary copies.
                attachments.forEach { (path, _, _) -> runCatching { java.io.File(path).delete() } }
            }
            return id
        } catch (e: Exception) {
            uncertain = forwardEvidence?.started == true && forwardEvidence.acceptedId == null
            throw e
        } finally {
            if (requireAllAttachments && !committed && !uncertain) kept.forEach { runCatching { it.file.delete() } }
        }
    }

    /**
     * Journal-owned Compose sources are originals, not disposable forward
     * staging. Prepare independent, exact copies, then insert all Room rows
     * transactionally. The original parts stay with the admission journal.
     */
    internal suspend fun saveFromCompose(
        context: Context, db: AppDb, convoId: Long, text: String,
        attachments: List<Triple<String, String, String>>, evidence: LocalAdmissionEvidence,
    ): Long? {
        if (text.isBlank() && attachments.isEmpty()) return null
        val root = java.io.File(context.filesDir, "parts")
        val kept = ArrayList<NotePart>()
        try {
            for ((path, mime, name) in attachments) {
                currentCoroutineContext().ensureActive()
                val src = ComposeNoteSource.directPart(root, path) ?: return null
                val copy = java.io.File.createTempFile("note-compose-", ".part", notesDir(context))
                kept.add(NotePart(mime, name, copy, inPlace = true))
                ComposeNoteSource.copy(src, copy)
            }
            val msg = MessageEntity(convoId = convoId, address = "", body = text,
                date = System.currentTimeMillis(), isMine = true, status = MsgStatus.NOTE, read = true)
            val id = db.withTransaction {
                if (kept.any { !it.file.isFile || it.file.length() <= 0L }) return@withTransaction null
                // Arm only after all copies are safely ready and immediately before Room writes.
                evidence.started = true
                checkNotNull(insertNote(context, db, convoId, msg, kept, requireAll = true))
            }
            // withTransaction returned normally, so the note and all parts are committed.
            evidence.acceptedId = id
            return id
        } finally {
            // An armed exception can leave a committed Room reference; retain
            // those independent copies instead of deleting by inference.
            if (!evidence.started) kept.forEach { runCatching { it.file.delete() } }
        }
    }

    private suspend fun insertNote(
        context: Context, db: AppDb, convoId: Long, m: MessageEntity, parts: List<NotePart>,
        requireAll: Boolean = false
    ): Long? {
        val files = parts.mapNotNull { p ->
            val f = if (p.inPlace) p.file.takeIf { it.isFile }
                else adopt(context, db, p.file, p.name, mayMove = true)
            f?.let { p to it }
        }
        if (requireAll) check(files.size == parts.size)
        if (m.body.isBlank() && files.isEmpty()) return null
        val id = db.messages().insert(m.copy(
            id = 0, convoId = convoId, address = "", isMine = true,
            status = MsgStatus.NOTE, read = true, isMms = files.isNotEmpty(),
            telephonyId = null, telephonyIsMms = false, scheduledAt = null,
            recipientStatuses = "", deliveryDebug = "", blockedByKeyword = false,
            elementsExtracted = false
        ))
        if (requireAll) check(id > 0)
        for ((p, f) in files) {
            var w = p.width; var h = p.height
            if (w == 0 && p.mime.startsWith("image/")) try {
                val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(f.path, o)
                w = o.outWidth.coerceAtLeast(0); h = o.outHeight.coerceAtLeast(0)
            } catch (_: Exception) {}
            val partId = db.parts().insert(PartEntity(messageId = id, mimeType = p.mime, filePath = f.absolutePath,
                fileName = p.name, size = f.length(), width = w, height = h))
            if (requireAll) check(partId > 0)
        }
        return id
    }

    /** Chat list: drop the notes chat when the switch is off; when on, make
     *  sure it is there (also while it is still empty) unless he archived or
     *  hid it. It is NOT pinned — the list's own sort places it by its
     *  latest note like any other chat. */
    suspend fun applyToList(context: Context, db: AppDb, list: List<ConversationEntity>): List<ConversationEntity> {
        val without = list.filter { !isNotes(it) }
        if (!enabled(context)) return without
        val n = ensure(context, db)
        return if (n.archived || n.hidden) without else without + n
    }

    /** Lists other than the main one (archived, hidden, pickers): only drop it when off. */
    fun filterOff(context: Context, list: List<ConversationEntity>): List<ConversationEntity> =
        if (enabled(context)) list else list.filter { !isNotes(it) }

    /** Notes (with their attachment rows) for carrying across a wipe
     *  (re-import / restore). The files themselves stay in parts/notes/. */
    suspend fun snapshot(db: AppDb): Pair<ConversationEntity, List<NoteIn>>? {
        val c = db.conversations().byKey(KEY) ?: return null
        return c to db.messages().allInConvo(c.id).map { m ->
            NoteIn(m, db.parts().byMessage(m.id).map { p ->
                NotePart(p.mimeType, p.fileName, java.io.File(p.filePath), inPlace = true,
                    width = p.width, height = p.height, expectedSize = p.size)
            })
        }
    }

    internal data class RestoreCounts(val added: Int, val rejected: Int)

    private fun header(note: NoteIn) = NoteRestoreIdentity.Header(
        note.msg.date, note.msg.body, note.msg.deletedAt,
        note.parts.map { NoteRestoreIdentity.PartHeader(it.name, it.mime) }
    )

    private fun readableSize(part: NotePart): Long? {
        if (!part.file.isFile) return null
        val bytes = part.file.length()
        return bytes.takeIf {
            it in 1L..NoteRestoreIdentity.MAX_PART_BYTES &&
                (part.expectedSize == 0L || part.expectedSize == it)
        }
    }

    /** Restore private notes atomically, without treating unverifiable local files as copies. */
    internal suspend fun putBack(
        context: Context, db: AppDb, convo: ConversationEntity?, notes: List<NoteIn>
    ): RestoreCounts {
        if (convo == null && notes.isEmpty()) return RestoreCounts(0, 0)
        val target = ensure(context, db)
        if (convo != null) {
            if (convo.customName.isNotBlank()) db.conversations().setCustomName(target.id, convo.customName)
            db.conversations().applyRestoredSettings(
                target.id, convo.pinned, convo.archived, false, false,
                convo.hidden, convo.draft, convo.customTone, convo.vibrateMode, convo.groupMode
            )
        }
        if (notes.isEmpty()) return RestoreCounts(0, 0)
        val restoreContext = currentCoroutineContext()
        val checkActive = { restoreContext.ensureActive() }
        val wanted = notes.mapTo(HashSet(), ::header)
        val datesAndText = wanted.mapTo(HashSet()) { Triple(it.date, it.text, it.deletedAt) }
        val stock = NoteRestoreIdentity.Stock()
        val privateNotes = notesDir(context).canonicalFile
        var localBudget = NoteRestoreIdentity.MAX_LOCAL_SCAN_BYTES
        for (m in db.messages().allInConvo(target.id)) {
            checkActive()
            if (Triple(m.date, m.body, m.deletedAt) !in datesAndText) continue
            val parts = db.parts().byMessage(m.id).sortedBy { it.id }.map { p ->
                NotePart(p.mimeType, p.fileName, java.io.File(p.filePath), expectedSize = p.size)
            }
            val localHeader = header(NoteIn(m, parts))
            if (localHeader !in wanted) continue
            val fingerprints = try {
                parts.map { part ->
                    val bytes = readableSize(part)
                    if (bytes == null || bytes > localBudget ||
                        part.file.canonicalFile.parentFile != privateNotes) null
                    else {
                        localBudget -= bytes
                        part.file.inputStream().use {
                            NoteRestoreIdentity.digest(it, bytes, checkActive = checkActive)
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { continue }
            if (fingerprints.none { it == null }) {
                stock.add(NoteRestoreIdentity.Identity(localHeader, fingerprints.filterNotNull()))
            }
        }

        var added = 0
        var rejected = 0
        for (note in notes) {
            checkActive()
            val copies = ArrayList<NotePart>(note.parts.size)
            var committed = false
            try {
                val fingerprints = note.parts.map { part ->
                    val bytes = checkNotNull(readableSize(part))
                    part.file.inputStream().use {
                        checkNotNull(NoteRestoreIdentity.digest(it, bytes, checkActive = checkActive))
                    }
                }
                if (stock.take(NoteRestoreIdentity.Identity(header(note), fingerprints))) continue
                for ((index, part) in note.parts.withIndex()) {
                    val suffix = part.name.substringAfterLast('.', "").takeIf {
                        it.matches(Regex("[A-Za-z0-9]{1,10}"))
                    }?.let { ".$it" } ?: ".part"
                    val dst = java.io.File.createTempFile("note-", suffix, privateNotes)
                    copies.add(part.copy(file = dst, inPlace = true))
                    val expected = fingerprints[index]
                    val copied = part.file.inputStream().use { input ->
                        dst.outputStream().use { output ->
                            NoteRestoreIdentity.digest(input, expected.bytes, output, checkActive)
                        }
                    }
                    check(expected == copied)
                }
                checkActive()
                // Do not run inside a caller's Room transaction. Keep each
                // note and all its parts atomic, and leave no rejected files.
                withContext(NonCancellable) {
                    db.withTransaction {
                        checkNotNull(insertNote(context, db, target.id, note.msg, copies, requireAll = true))
                    }
                    committed = true
                }
                added++
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                rejected++
            } finally {
                if (!committed) copies.forEach { runCatching { it.file.delete() } }
            }
        }
        return RestoreCounts(added, rejected)
    }
}
