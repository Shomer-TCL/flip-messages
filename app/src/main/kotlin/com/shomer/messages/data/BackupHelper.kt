package com.shomer.messages.data

import androidx.room.withTransaction
import android.content.Context
import com.shomer.messages.util.PhoneUtils
import android.net.Uri
import android.provider.Telephony
import android.util.JsonReader
import android.util.JsonWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Full backup of the Nova database into a single zip:
 *   data.json      — conversations, messages, parts (metadata), elements, keywords
 *   parts/<file>   — every stored attachment file
 * Restore merges messages into Android's system store and the app database.
 * Existing message history, local drafts and schedules are not cleared.
 */
object BackupHelper {

    // v2: + conversation customName, message deliveryDebug, keywords2 (full
    // keyword entities: mode / numbers / caseSensitive), broadcastCopies
    // registry, and restore-side re-application of per-recipient statuses.
    // Old readers still restore v2 backups: unknown names are skipped, and
    // "keywords" stays a plain string array alongside "keywords2".
    // v3: + "content" in data.json ("all" / "sms" / "mms"),
    // + manifest.json and settings.json zip entries. Old readers only look at
    // data.json and parts/ and skip unknown names, so they still restore v3
    // (an SMS-only or MMS-only backup simply has fewer messages in it).
    const val VERSION = 3

    /** What to put in a backup. */
    enum class Content(val id: String) {
        ALL("all"), SMS("sms"), MMS("mms");
        companion object {
            fun from(id: String?): Content = values().firstOrNull { it.id == id } ?: ALL
        }
    }

    /** Result shown to the user: [message] is short plain English. */
    data class Outcome(
        val ok: Boolean,
        val message: String? = null,
        val settingsApplied: Boolean = false,
        val cancelled: Boolean = false
    )

    /** A backup / settings file found on the phone. [where] is a short
     *  folder label like "D-SMS/Backups". */
    data class LocalBackup(val displayName: String, val uri: Uri, val where: String = "")

    /** Which files to look for. */
    enum class FileKind(val prefix: String, val ext: String) {
        BACKUP("nova-backup-", ".zip"), SETTINGS("nova-settings-", ".json")
    }

    private data class RestorePart(
        val oldMessageId: Long, val mime: String, val name: String,
        val storedName: String, val size: Long
    )

    /** percent 0..100 for determinate progress, -1 for "working, size unknown". */
    fun interface Progress {
        fun report(percent: Int, detail: String?)
    }

    private const val PAGE = 500
    private const val RESTORE_JSON_BYTES = 24L * 1024 * 1024
    private const val RESTORE_SMALL_ENTRY_BYTES = 512L * 1024
    private const val RESTORE_PART_BYTES = 32L * 1024 * 1024
    private const val RESTORE_FREE_RESERVE = 16L * 1024 * 1024
    private val restoreGate = RestoreGate()

    // ---------------------------------------------------------------- errors

    /** Turns an error into a short plain-English reason for the user. The
     *  technical detail goes to the diagnostic log only. */
    fun reasonFor(context: Context, t: Throwable, reading: Boolean): String {
        runCatching {
            com.shomer.messages.util.DiagLog.log(
                context, "backup", "${if (reading) "restore" else "backup"} error: " +
                    "${t::class.java.simpleName}: ${t.message}"
            )
        }
        val msg = (t.message ?: "") + " " + (t.cause?.message ?: "")
        val res = when {
            t is MissingMessageAttachment -> com.shomer.messages.R.string.backup_missing_attachment
            t is RestoreTooLarge -> com.shomer.messages.R.string.restore_archive_too_large
            t is OutOfMemoryError -> com.shomer.messages.R.string.err_out_of_memory
            msg.contains("ENOSPC") || msg.contains("No space", true) ->
                com.shomer.messages.R.string.err_no_space
            t is java.util.zip.ZipException || t is android.util.MalformedJsonException ||
                t is IllegalStateException && reading ->
                com.shomer.messages.R.string.err_bad_file
            t is java.io.FileNotFoundException || t is SecurityException ->
                if (reading) com.shomer.messages.R.string.err_cant_read
                else com.shomer.messages.R.string.err_cant_write
            t is java.io.IOException ->
                if (reading) com.shomer.messages.R.string.err_cant_read
                else com.shomer.messages.R.string.err_cant_write
            else -> com.shomer.messages.R.string.err_unknown
        }
        return context.getString(res)
    }

    // ---------------------------------------------------------------- settings file

    /** Writes the settings JSON to the D-SMS/Settings folder (Saver). */
    fun saveSettingsToDownloads(context: Context): Outcome {
        val name = com.shomer.messages.util.SettingsBackup.fileName()
        var nd: com.shomer.messages.ui.Saver.Target? = null
        return try {
            nd = com.shomer.messages.ui.Saver.openNew(context, name, "application/json",
                com.shomer.messages.ui.Saver.Kind.SETTINGS)
                ?: throw java.io.IOException("no folder")
            nd.out.use { com.shomer.messages.util.SettingsBackup.write(context, it) }
            nd.publish()
            Outcome(true, context.getString(
                com.shomer.messages.R.string.settings_saved_to, "${nd.label}/$name"))
        } catch (e: Exception) {
            nd?.discard?.invoke()
            Outcome(false, reasonFor(context, e, reading = false))
        } catch (e: OutOfMemoryError) {
            nd?.discard?.invoke()
            Outcome(false, reasonFor(context, e, reading = false))
        }
    }

    /** Applies a picked settings file (.json, or a backup .zip with settings inside). */
    fun restoreSettings(context: Context, uri: Uri): Outcome {
        if (!restoreGate.enter()) return Outcome(false, context.getString(
            com.shomer.messages.R.string.restore_already_running))
        return try {
            val parsed = com.shomer.messages.util.SettingsBackup.readFromUri(context, uri)
                ?: return Outcome(false, context.getString(
                    com.shomer.messages.R.string.err_not_settings_file))
            com.shomer.messages.util.SettingsBackup.apply(context, parsed)
            Outcome(true, null, settingsApplied = true)
        } catch (e: Exception) {
            Outcome(false, reasonFor(context, e, reading = true))
        } catch (e: OutOfMemoryError) {
            Outcome(false, reasonFor(context, e, reading = true))
        } finally {
            restoreGate.leave()
        }
    }

    // ---------------------------------------------------------------- export

    suspend fun export(
        context: Context, uri: Uri, content: Content = Content.ALL,
        progress: Progress = Progress { _, _ -> }
    ): Outcome {
        var staged: File? = null
        return try {
            // Validate every attachment before touching the selected
            // destination. The picker may have selected an existing backup.
            val complete = File.createTempFile("message_backup_", ".pending", context.cacheDir)
            staged = complete
            complete.outputStream().use { exportToStream(context, it, content, progress) }
            val out = context.contentResolver.openOutputStream(uri, "wt")
                ?: return Outcome(false, context.getString(com.shomer.messages.R.string.err_cant_write))
            out.use { target -> complete.inputStream().use { it.copyTo(target) } }
            Outcome(true)
        } catch (e: Cancelled) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Outcome(false, reasonFor(context, e, reading = false))
        } catch (e: OutOfMemoryError) {
            Outcome(false, reasonFor(context, e, reading = false))
        } finally {
            staged?.delete()
        }
    }

    /** Thrown from a progress callback when the user pressed Cancel. */
    class Cancelled : Exception("cancelled")

    /** Writes the backup straight to D-SMS/Backups (Saver; no file picker). */
    suspend fun exportToDownloads(
        context: Context, content: Content = Content.ALL,
        progress: Progress = Progress { _, _ -> }
    ): Outcome {
        val name = "nova-backup-" + java.text.SimpleDateFormat(
            "yyyyMMdd-HHmm", java.util.Locale.US
        ).format(java.util.Date()) + ".zip"
        var nd: com.shomer.messages.ui.Saver.Target? = null
        return try {
            nd = com.shomer.messages.ui.Saver.openNew(context, name, "application/zip",
                com.shomer.messages.ui.Saver.Kind.BACKUPS)
                ?: throw java.io.IOException("no folder")
            nd.out.use { exportToStream(context, it, content, progress) }
            nd.publish()
            Outcome(true, context.getString(
                com.shomer.messages.R.string.backup_saved_to, "${nd.label}/$name"))
        } catch (e: Cancelled) {
            // Cancel: the half-written zip is removed
            nd?.discard?.invoke()
            throw e
        } catch (e: Exception) {
            nd?.discard?.invoke()
            Outcome(false, reasonFor(context, e, reading = false))
        } catch (e: OutOfMemoryError) {
            nd?.discard?.invoke()
            Outcome(false, reasonFor(context, e, reading = false))
        }
    }

    // ---------------------------------------------------------------- finding files

    /** Only used when the ROM has no document picker. No recursive scan. */
    fun legacyRestoreFolders(context: Context, kind: FileKind): List<Pair<File, String>> {
        @Suppress("DEPRECATION")
        val downloads = android.os.Environment
            .getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
        val saverKind = if (kind == FileKind.BACKUP) com.shomer.messages.ui.Saver.Kind.BACKUPS
            else com.shomer.messages.ui.Saver.Kind.SETTINGS
        return (com.shomer.messages.ui.Saver.lookIn(context, saverKind) +
            listOf(File(downloads, "D-SMS/${saverKind.folder}") to "Download/D-SMS/${saverKind.folder}",
                File(downloads, "D-SMS") to "Download/D-SMS", downloads to "Download"))
            .distinctBy { it.first.absolutePath }
    }

    /** Same-install MediaStore entries and known legacy locations only. */
    fun findLocal(context: Context, kind: FileKind): List<LocalBackup> {
        val out = ArrayList<LocalBackup>()
        val dirs = legacyRestoreFolders(context, kind)
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            try {
                context.contentResolver.query(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(android.provider.MediaStore.Downloads._ID,
                        android.provider.MediaStore.Downloads.DISPLAY_NAME,
                        android.provider.MediaStore.Downloads.RELATIVE_PATH),
                    android.provider.MediaStore.Downloads.DISPLAY_NAME + " LIKE ?",
                    arrayOf(kind.prefix + "%" + kind.ext),
                    android.provider.MediaStore.Downloads.DATE_ADDED + " DESC"
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        val name = c.getString(1) ?: continue
                        val rel = (c.getString(2) ?: "").trimEnd('/')
                        out.add(LocalBackup(name, android.content.ContentUris.withAppendedId(
                            android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, id),
                            rel.ifBlank { "Download" }))
                    }
                }
            } catch (_: Exception) {}
        }
        for ((dir, label) in dirs) {
            val files = try {
                dir.listFiles { f ->
                    f.isFile && f.name.startsWith(kind.prefix) && f.name.endsWith(kind.ext, true)
                }
            } catch (_: Exception) { null }
            if (files == null) continue
            for (f in files) {
                if (!f.canRead()) continue
                out.add(LocalBackup(f.name, Uri.fromFile(f), label))
            }
        }
        // newest first: the names carry yyyyMMdd-HHmm
        return out.distinctBy { it.displayName to it.where }
            .sortedByDescending { it.displayName }
    }

    // ---------------------------------------------------------------- writing the zip

    /** Streams the backup: messages / parts / elements are read in pages of
     *  [PAGE] rows and written straight into the zip with JsonWriter, so even
     *  a huge history never sits in memory at once. Throws on failure. */
    private suspend fun exportToStream(
        context: Context, rawOut: java.io.OutputStream, content: Content,
        progress: Progress = Progress { _, _ -> }
    ) {
        val repo = Repo.get(context)
        progress.report(-1, null)
        val convos = repo.db.conversations().all()           // small: one row per chat
        val keywords = repo.db.keywords().all()
        val msgCount = when (content) {
            Content.ALL -> repo.db.messages().count()
            Content.SMS -> repo.db.messages().countOfKind(false)
            Content.MMS -> repo.db.messages().countOfKind(true)
        }
        val partCount = if (content == Content.SMS) 0 else repo.db.parts().count()
        val elemCount = repo.db.elements().count()
        val total = (convos.size + msgCount + partCount * 2 + elemCount).coerceAtLeast(1)
        var done = 0
        fun tick(n: Int = 1) {
            done += n
            if (done % 50 == 0 || done >= total) progress.report((done * 100L / total).toInt().coerceAtMost(100), null)
        }
        val kindId = when (content) { Content.ALL -> 0; Content.SMS -> 1; Content.MMS -> 2 }

        val zip = ZipOutputStream(rawOut.buffered(64 * 1024))

        // ---- manifest.json (new in v3; old readers ignore it) ----
        zip.putNextEntry(ZipEntry("manifest.json"))
        JsonWriter(OutputStreamWriter(NonClosingOutputStream(zip), Charsets.UTF_8)).apply {
            beginObject()
            name("format").value("nova-backup")
            name("version").value(VERSION.toLong())
            name("content").value(content.id)
            name("created").value(System.currentTimeMillis())
            name("app").value(try {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
            } catch (_: Exception) { "" })
            name("hasSettings").value(true)
            endObject()
            flush()
        }
        zip.closeEntry()

        // ---- data.json ----
        zip.putNextEntry(ZipEntry("data.json"))
        val w = JsonWriter(java.io.BufferedWriter(
            OutputStreamWriter(NonClosingOutputStream(zip), Charsets.UTF_8), 32 * 1024))
        w.beginObject()
        w.name("version").value(VERSION.toLong())
        w.name("content").value(content.id)

        w.name("conversations").beginArray()
        for (c in convos) {
            w.beginObject()
            w.name("id").value(c.id)
            w.name("convoKey").value(c.convoKey)
            w.name("addresses").value(c.addresses)
            w.name("cachedNames").value(c.cachedNames)
            w.name("cachedPhotoUri").value(c.cachedPhotoUri)
            w.name("isGroup").value(c.isGroup)
            w.name("groupMode").value(c.groupMode.toLong())
            w.name("customName").value(c.customName)
            w.name("snippet").value(c.snippet)
            w.name("snippetDate").value(c.snippetDate)
            w.name("snippetIsMine").value(c.snippetIsMine)
            w.name("unreadCount").value(c.unreadCount.toLong())
            w.name("pinned").value(c.pinned)
            w.name("archived").value(c.archived)
            w.name("muted").value(c.muted)
            w.name("notifBlocked").value(c.notifBlocked)
            w.name("hidden").value(c.hidden)
            w.name("draft").value(c.draft)
            w.name("customTone").value(c.customTone)
            w.name("vibrateMode").value(c.vibrateMode.toLong())
            w.endObject()
            tick()
        }
        w.endArray()

        w.name("messages").beginArray()
        var lastId = 0L
        while (true) {
            val page = when (content) {
                Content.ALL -> repo.db.messages().pageAfter(lastId, PAGE)
                Content.SMS -> repo.db.messages().pageAfterOfKind(lastId, false, PAGE)
                Content.MMS -> repo.db.messages().pageAfterOfKind(lastId, true, PAGE)
            }
            if (page.isEmpty()) break
            for (m in page) {
                w.beginObject()
                w.name("id").value(m.id)
                w.name("convoId").value(m.convoId)
                w.name("address").value(m.address)
                w.name("body").value(m.body)
                w.name("date").value(m.date)
                w.name("isMine").value(m.isMine)
                w.name("status").value(m.status.toLong())
                w.name("read").value(m.read)
                w.name("locked").value(m.locked)
                if (m.deletedAt != null) w.name("deletedAt").value(m.deletedAt)
                w.name("isMms").value(m.isMms)
                w.name("subId").value(m.subId.toLong())
                if (m.scheduledAt != null) w.name("scheduledAt").value(m.scheduledAt)
                w.name("blockedByKeyword").value(m.blockedByKeyword)
                w.name("recipientStatuses").value(m.recipientStatuses)
                if (m.deliveryDebug.isNotBlank()) w.name("deliveryDebug").value(m.deliveryDebug)
                w.name("elementsExtracted").value(m.elementsExtracted)
                w.endObject()
                tick()
            }
            lastId = page.last().id
            if (page.size < PAGE) break
        }
        w.endArray()

        val declaredParts = java.security.MessageDigest.getInstance("SHA-256")
        val writtenParts = java.security.MessageDigest.getInstance("SHA-256")
        fun recordPart(index: java.security.MessageDigest, part: PartEntity, name: String) {
            val row = "${part.id}:${part.messageId}:${part.size}:$name"
            index.update(row.toByteArray(Charsets.UTF_8))
            index.update(0.toByte())
        }
        w.name("parts").beginArray()
        if (content != Content.SMS) {
            lastId = 0L
            while (true) {
                val page = repo.db.parts().pageAfter(lastId, PAGE)
                if (page.isEmpty()) break
                for (p in page) {
                    if (!includeBackupPart(repo, p, content)) continue
                    w.beginObject()
                    w.name("messageId").value(p.messageId)
                    w.name("mimeType").value(p.mimeType)
                    w.name("fileName").value(p.fileName)
                    val name = AttachmentCompleteness.archiveEntry(p.id, File(p.filePath).name)
                    recordPart(declaredParts, p, name)
                    w.name("storedName").value(name)
                    w.name("size").value(p.size)
                    w.endObject()
                    tick()
                }
                lastId = page.last().id
                if (page.size < PAGE) break
            }
        }
        w.endArray()

        w.name("elements").beginArray()
        lastId = 0L
        while (true) {
            val page = repo.db.elements().pageAfter(lastId, kindId, PAGE)
            if (page.isEmpty()) break
            for (e in page) {
                w.beginObject()
                w.name("messageId").value(e.messageId)
                w.name("type").value(e.type.toLong())
                w.name("value").value(e.value)
                w.endObject()
                tick()
            }
            lastId = page.last().id
            if (page.size < PAGE) break
        }
        w.endArray()

        // legacy plain strings, so OLD app versions can still
        // restore this backup without choking on objects
        w.name("keywords").beginArray()
        for (k in keywords) w.value(k.keyword)
        w.endArray()

        // the full keyword entities: sender scope mode, listed
        // numbers, case sensitivity (lost by the legacy format)
        w.name("keywords2").beginArray()
        for (k in keywords) {
            w.beginObject()
            w.name("keyword").value(k.keyword)
            w.name("mode").value(k.mode.toLong())
            w.name("numbers").value(k.numbers)
            w.name("caseSensitive").value(k.caseSensitive)
            w.endObject()
        }
        w.endArray()

        // broadcast-copy registry: on a same-phone restore the
        // telephony rows survive, and the re-import needs these
        // entries or old fan-out copies come back as duplicates.
        // Cross-phone it's inert: SMS entries match on id AND
        // same-day date, which another phone's rows won't satisfy.
        w.name("broadcastCopies").value(
            com.shomer.messages.util.Prefs.get(context).broadcastCopyMap)

        w.endObject()
        w.flush()
        zip.closeEntry()

        // ---- settings.json (new in v3) ----
        zip.putNextEntry(ZipEntry(com.shomer.messages.util.SettingsBackup.ZIP_ENTRY))
        com.shomer.messages.util.SettingsBackup.write(context, zip)
        zip.closeEntry()

        // ---- attachment files (second paged pass over parts) ----
        if (content != Content.SMS) {
            lastId = 0L
            while (true) {
                val page = repo.db.parts().pageAfter(lastId, PAGE)
                if (page.isEmpty()) break
                for (p in page) {
                    tick()
                    if (!includeBackupPart(repo, p, content)) continue
                    val name = AttachmentCompleteness.archiveEntry(p.id, File(p.filePath).name)
                    progress.report((done * 100L / total).toInt().coerceAtMost(100), p.fileName)
                    zip.putNextEntry(ZipEntry("parts/$name"))
                    val actual = repo.writeCompleteAttachment(p, zip)
                    if (p.size > 0 && p.size != actual) throw MissingMessageAttachment()
                    recordPart(writtenParts, p, name)
                    zip.closeEntry()
                }
                lastId = page.last().id
                if (page.size < PAGE) break
            }
        }
        if (!declaredParts.digest().contentEquals(writtenParts.digest())) throw MissingMessageAttachment()
        zip.finish()
        zip.flush()
    }

    private suspend fun includeBackupPart(repo: Repo, part: PartEntity, content: Content): Boolean {
        val parent = repo.db.messages().byId(part.messageId) ?: return false
        return content == Content.ALL || (content == Content.MMS && parent.isMms)
    }

    fun canRestoreMessages(context: Context): Boolean =
        Telephony.Sms.getDefaultSmsPackage(context) == context.packageName

    private fun restoreRoleRequired(context: Context) =
        Outcome(false, context.getString(com.shomer.messages.R.string.restore_requires_default_sms))

    private class RestoreRoleLost : Exception()
    private class RestoreStoreUnavailable : Exception()

    /** Restores a backup zip. Handles all three kinds (both / SMS only /
     *  MMS only): Phase 1 only ADDS to the system store, and Phase 2 rebuilds
     *  the app database from the whole system store, so the kind that is not
     *  in the file is kept as it is on the phone. If the zip carries a
     *  settings.json, those settings are put back too. */
    /** [cancelled] is checked between messages while writing (Phase 1).
     *  On Cancel the writing stops at a message boundary; completed provider
     *  writes remain, but the app database is not wiped and imported settings
     *  are not applied. An additive re-import may show messages already written.
     *  A retry checks the provider again before inserting. */
    suspend fun restore(context: Context, uri: Uri, progress: Progress = Progress { _, _ -> },
                        cancelled: () -> Boolean = { false },
                        stopNotAllowed: () -> Unit = {}): Outcome {
        if (!restoreGate.enter()) return Outcome(false, context.getString(
            com.shomer.messages.R.string.restore_already_running))
        return try {
            restoreOnce(context, uri, progress, cancelled, stopNotAllowed)
        } finally {
            restoreGate.leave()
        }
    }

    private suspend fun restoreOnce(context: Context, uri: Uri, progress: Progress,
                                    cancelled: () -> Boolean, stopNotAllowed: () -> Unit): Outcome {
        if (!canRestoreMessages(context)) return restoreRoleRequired(context)
        val repo = Repo.get(context)
        var stoppedAt = -1
        var tempDir: File? = null
        var ownsSyncPause = false
        var insertedSms = 0
        var insertedMms = 0
        var notRestored = 0
        var pausedSchedules = 0
        var settings: com.shomer.messages.util.SettingsBackup.Parsed? = null
        var content = Content.ALL
        return try {
            progress.report(-1, null)
            data class RConvo(val oldId: Long, val entity: ConversationEntity)
            data class RMsg(val oldId: Long, val oldConvoId: Long, val entity: MessageEntity)

            val convos = ArrayList<RConvo>()
            val messages = ArrayList<RMsg>()
            val parts = ArrayList<RestorePart>()
            val keywords = ArrayList<String>()
            val keywords2 = ArrayList<KeywordEntity>()
            var restoredRegistry = ""

            // part files land in a TEMP dir first: they get written into the system
            // store, and the import then copies them back into app storage itself
            // Only this restore lane creates these folders. Clear abandoned staging
            // from a terminated process while the single-flight gate is held.
            context.cacheDir.listFiles()?.filter { it.name.startsWith("restore_parts_") }
                ?.forEach { runCatching { it.deleteRecursively() } }
            val stage = File(context.cacheDir, "restore_parts_" + java.util.UUID.randomUUID())
            if (!stage.mkdir()) throw java.io.IOException("cannot stage restore")
            tempDir = stage
            val budget = RestoreBudget(checkCancelled = { if (cancelled()) throw Cancelled() })
            var sawData = false

            context.contentResolver.openInputStream(uri)?.use { raw ->
                ZipInputStream(raw.buffered()).use { zip ->
                    var entry: ZipEntry? = zip.nextEntry
                    while (entry != null) {
                        if (cancelled()) throw Cancelled()
                        val name = entry.name
                        val limit = when {
                            name == "data.json" -> RESTORE_JSON_BYTES
                            name.startsWith("parts/") -> RESTORE_PART_BYTES
                            else -> RESTORE_SMALL_ENTRY_BYTES
                        }
                        val expanded = budget.entry(zip, limit)
                        if (name == "data.json") {
                            if (sawData) throw java.util.zip.ZipException("duplicate message data")
                            sawData = true
                            val r = JsonReader(InputStreamReader(expanded, Charsets.UTF_8))
                            r.beginObject()
                            while (r.hasNext()) {
                                when (r.nextName()) {
                                    "conversations" -> {
                                        r.beginArray()
                                        while (r.hasNext()) {
                                            budget.record()
                                            var id = 0L; var key = ""; var addrs = ""; var names = ""
                                            var photo = ""; var isGroup = false; var mode = 0
                                            var snippet = ""; var sDate = 0L; var sMine = false; var unread = 0
                                            var pinned = false; var archived = false; var muted = false
                                            var nBlocked = false; var hidden = false; var draft = ""
                                            var tone = ""; var vibMode = 0; var customName = ""
                                            r.beginObject()
                                            while (r.hasNext()) when (r.nextName()) {
                                                "id" -> id = r.nextLong()
                                                "convoKey" -> key = r.nextString()
                                                "addresses" -> addrs = r.nextString()
                                                "cachedNames" -> names = r.nextString()
                                                "cachedPhotoUri" -> photo = r.nextString()
                                                "isGroup" -> isGroup = r.nextBoolean()
                                                "groupMode" -> mode = r.nextInt()
                                                "snippet" -> snippet = r.nextString()
                                                "snippetDate" -> sDate = r.nextLong()
                                                "snippetIsMine" -> sMine = r.nextBoolean()
                                                "unreadCount" -> unread = r.nextInt()
                                                "pinned" -> pinned = r.nextBoolean()
                                                "archived" -> archived = r.nextBoolean()
                                                "muted" -> muted = r.nextBoolean()
                                                "notifBlocked" -> nBlocked = r.nextBoolean()
                                                "hidden" -> hidden = r.nextBoolean()
                                                "draft" -> draft = r.nextString()
                                                "customTone" -> tone = r.nextString()
                                                "vibrateMode" -> vibMode = r.nextInt()
                                                "customName" -> customName = r.nextString()
                                                else -> r.skipValue()
                                            }
                                            r.endObject()
                                            convos.add(RConvo(id, ConversationEntity(
                                                convoKey = key, addresses = addrs, cachedNames = names,
                                                cachedPhotoUri = photo, isGroup = isGroup, groupMode = mode,
                                                customName = customName,
                                                snippet = snippet, snippetDate = sDate, snippetIsMine = sMine,
                                                unreadCount = unread, pinned = pinned, archived = archived,
                                                muted = muted, notifBlocked = nBlocked, hidden = hidden, draft = draft,
                                                customTone = tone, vibrateMode = vibMode
                                            )))
                                        }
                                        r.endArray()
                                    }
                                    "messages" -> {
                                        r.beginArray()
                                        while (r.hasNext()) {
                                            budget.record()
                                            var id = 0L; var convoId = 0L; var address = ""; var body = ""
                                            var date = 0L; var isMine = false; var status = 0; var read = true
                                            var locked = false; var deletedAt: Long? = null; var isMms = false
                                            var subId = -1; var scheduledAt: Long? = null; var blocked = false
                                            var rStatuses = ""; var extracted = true
                                            var dDebug = ""
                                            r.beginObject()
                                            while (r.hasNext()) when (r.nextName()) {
                                                "id" -> id = r.nextLong()
                                                "convoId" -> convoId = r.nextLong()
                                                "address" -> address = r.nextString()
                                                "body" -> body = r.nextString()
                                                "date" -> date = r.nextLong()
                                                "isMine" -> isMine = r.nextBoolean()
                                                "status" -> status = r.nextInt()
                                                "read" -> read = r.nextBoolean()
                                                "locked" -> locked = r.nextBoolean()
                                                "deletedAt" -> deletedAt = r.nextLong()
                                                "isMms" -> isMms = r.nextBoolean()
                                                "subId" -> subId = r.nextInt()
                                                "scheduledAt" -> scheduledAt = r.nextLong()
                                                "blockedByKeyword" -> blocked = r.nextBoolean()
                                                "recipientStatuses" -> rStatuses = r.nextString()
                                                "deliveryDebug" -> dDebug = r.nextString()
                                                "elementsExtracted" -> extracted = r.nextBoolean()
                                                else -> r.skipValue()
                                            }
                                            r.endObject()
                                            messages.add(RMsg(id, convoId, MessageEntity(
                                                convoId = 0, address = address, body = body, date = date,
                                                isMine = isMine, status = status, read = read, locked = locked,
                                                deletedAt = deletedAt, isMms = isMms, subId = subId,
                                                scheduledAt = scheduledAt, blockedByKeyword = blocked,
                                                recipientStatuses = rStatuses, deliveryDebug = dDebug,
                                                elementsExtracted = extracted
                                            )))
                                        }
                                        r.endArray()
                                    }
                                    "parts" -> {
                                        r.beginArray()
                                        while (r.hasNext()) {
                                            budget.record()
                                            var mid = 0L; var mime = ""; var name = ""; var stored = ""; var size = 0L
                                            r.beginObject()
                                            while (r.hasNext()) when (r.nextName()) {
                                                "messageId" -> mid = r.nextLong()
                                                "mimeType" -> mime = r.nextString()
                                                "fileName" -> name = r.nextString()
                                                "storedName" -> stored = r.nextString()
                                                "size" -> size = r.nextLong()
                                                else -> r.skipValue()
                                            }
                                            r.endObject()
                                            parts.add(RestorePart(mid, mime, name, stored, size))
                                        }
                                        r.endArray()
                                    }
                                    "keywords" -> {
                                        r.beginArray()
                                        while (r.hasNext()) { budget.record(); keywords.add(r.nextString()) }
                                        r.endArray()
                                    }
                                    "keywords2" -> {
                                        r.beginArray()
                                        while (r.hasNext()) {
                                            budget.record()
                                            var kw = ""; var kMode = 0; var kNums = ""; var kCase = false
                                            r.beginObject()
                                            while (r.hasNext()) when (r.nextName()) {
                                                "keyword" -> kw = r.nextString()
                                                "mode" -> kMode = r.nextInt()
                                                "numbers" -> kNums = r.nextString()
                                                "caseSensitive" -> kCase = r.nextBoolean()
                                                else -> r.skipValue()
                                            }
                                            r.endObject()
                                            if (kw.isNotBlank()) keywords2.add(KeywordEntity(
                                                keyword = kw, mode = kMode, numbers = kNums,
                                                caseSensitive = kCase
                                            ))
                                        }
                                        r.endArray()
                                    }
                                    "broadcastCopies" -> restoredRegistry = r.nextString()
                                    else -> r.skipValue()
                                }
                            }
                            r.endObject()
                        } else if (name == com.shomer.messages.util.SettingsBackup.ZIP_ENTRY) {
                            // small file; a bad one must not stop the message restore
                            settings = try {
                                com.shomer.messages.util.SettingsBackup.read(expanded)
                            } catch (e: RestoreTooLarge) { throw e }
                            catch (e: Cancelled) { throw e }
                            catch (_: Exception) { null }
                        } else if (name == "manifest.json") {
                            try {
                                val mr = JsonReader(InputStreamReader(expanded, Charsets.UTF_8))
                                mr.beginObject()
                                while (mr.hasNext()) {
                                    if (mr.nextName() == "content") content = Content.from(mr.nextString())
                                    else mr.skipValue()
                                }
                                mr.endObject()
                            } catch (e: RestoreTooLarge) { throw e }
                            catch (e: Cancelled) { throw e }
                            catch (_: Exception) {}
                        } else if (name.startsWith("parts/") && !entry.isDirectory) {
                            val safe = File(name).name
                            if (safe.isBlank() || safe == "." || safe == ".." || safe != name.removePrefix("parts/")) {
                                throw java.util.zip.ZipException("invalid part name")
                            }
                            val output = File(stage, safe)
                            if (!output.createNewFile()) throw java.util.zip.ZipException("duplicate part")
                            val free = stage.usableSpace
                            val available = if (free > 0L) (free - RESTORE_FREE_RESERVE).coerceAtLeast(0) else Long.MAX_VALUE
                            output.outputStream().use { out ->
                                val block = ByteArray(8192)
                                var written = 0L
                                while (true) {
                                    val count = expanded.read(block)
                                    if (count < 0) break
                                    written += count
                                    if (written > available) throw java.io.IOException("No space for restore")
                                    out.write(block, 0, count)
                                }
                            }
                        }
                        // Do not let ZipInputStream.closeEntry drain an uncounted entry.
                        val remainder = ByteArray(8192)
                        while (expanded.read(remainder) != -1) { }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }
            } ?: return Outcome(false, context.getString(
                com.shomer.messages.R.string.err_cant_read))

            runCatching {
                com.shomer.messages.util.DiagLog.log(context, "backup",
                    "restore: content=${content.id} convos=${convos.size} msgs=${messages.size} " +
                        "parts=${parts.size} settings=${settings != null}")
            }
            if (!sawData) return Outcome(false, context.getString(
                com.shomer.messages.R.string.err_bad_file))
            if (convos.isEmpty() && messages.isEmpty()) return Outcome(false, context.getString(
                com.shomer.messages.R.string.err_empty_backup))

            val resolver = context.contentResolver
            val convoById = convos.associateBy { it.oldId }
            val partsByMsg = parts.groupBy { it.oldMessageId }

            // ---- identify this phone's own number(s), including from the backup
            //      itself: in a legacy 2-address conversation with received messages,
            //      the address that is never a sender anywhere is our own number ----
            val receivedSenders = messages.filter { !it.entity.isMine }
                .map { PhoneUtils.normalize(it.entity.address) }.toHashSet()
            val ownGuesses = HashSet<String>()
            // one pass instead of scanning every message once
            // PER conversation (was conversations x messages)
            val convosWithReceived = messages.asSequence().filter { !it.entity.isMine }
                .map { it.oldConvoId }.toHashSet()
            for (c in convos) {
                val addrs = c.entity.addresses.split("|").filter { it.isNotBlank() }
                if (addrs.size != 2) continue
                val hasReceived = c.oldId in convosWithReceived
                if (!hasReceived) continue
                for (a in addrs) {
                    val n = PhoneUtils.normalize(a)
                    if (n !in receivedSenders) ownGuesses.add(n)
                }
            }
            val own = repo.ownNumbersForRestore() + ownGuesses

            // ---- Phase 1: write real messages into the SYSTEM store ----
            val placeholderBody = context.getString(
                com.shomer.messages.R.string.mms_not_downloaded)

            fun requireDefaultSmsRole() {
                if (!canRestoreMessages(context)) throw RestoreRoleLost()
            }

            fun readSmsKeys(candidates: Set<RestoreSmsKey>): HashSet<RestoreSmsKey> {
                if (candidates.isEmpty()) return hashSetOf()
                val from = candidates.minOf { it.date }
                val to = candidates.maxOf { it.date }
                val cursor = resolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(Telephony.Sms.DATE, Telephony.Sms.ADDRESS, Telephony.Sms.BODY,
                        Telephony.Sms.TYPE),
                    "${Telephony.Sms.DATE} >= ? AND ${Telephony.Sms.DATE} <= ?",
                    arrayOf(from.toString(), to.toString()),
                    null
                ) ?: throw RestoreStoreUnavailable()
                return cursor.use { c ->
                    val keys = HashSet<RestoreSmsKey>()
                    while (c.moveToNext()) {
                        val type = c.getInt(3)
                        if (type == Telephony.Sms.MESSAGE_TYPE_DRAFT) continue
                        val key = RestoreSmsKey(c.getLong(0), c.getString(1).orEmpty().trim(),
                            c.getString(2).orEmpty(), type != Telephony.Sms.MESSAGE_TYPE_INBOX)
                        if (key in candidates) keys.add(key)
                    }
                    keys
                }
            }

            // If Android's provider cannot be read, do not guess it is empty.
            requireDefaultSmsRole()
            val notesOldIds = convos.filter { NotesChat.isNotes(it.entity) }.mapTo(HashSet()) { it.oldId }
            fun smsTargets(m: RMsg): List<String> {
                val e = m.entity
                if (!e.isMine) return listOf(e.address)
                return e.address.split("|", limit = 129).filter { it.isNotBlank() }
                    .ifEmpty { convoById[m.oldConvoId]?.entity?.addresses?.split("|", limit = 129)
                        ?.filter { it.isNotBlank() }.orEmpty() }
            }
            val candidates = HashSet<RestoreSmsKey>()
            for (m in messages) {
                val e = m.entity
                if (e.isMms || e.deletedAt != null || m.oldConvoId in notesOldIds ||
                    RestoreSchedulePolicy.keepsLocal(e.status, e.scheduledAt)) continue
                val targets = smsTargets(m)
                if (targets.size > 128) throw RestoreTooLarge()
                for (address in targets) {
                    if (candidates.add(RestoreSmsKey(e.date, address.trim(), e.body, e.isMine)) &&
                        candidates.size > 120_000) throw RestoreTooLarge()
                }
            }
            val smsSeen = readSmsKeys(candidates)
            candidates.clear()
            // Date and direction only narrow the candidates. Unreadable or
            // incomplete phone rows never count as copies of a backup message.
            val mmsSlots = messages.asSequence().map { it.entity }.filter {
                it.isMms && it.deletedAt == null && !RestoreSchedulePolicy.keepsLocal(it.status, it.scheduledAt)
            }.map { MmsRestoreMatcher.Slot(it.date / 1000, it.isMine) }.toSet()
            // Guessed/learned numbers remain compatible with the legacy writer,
            // but are never enough evidence to erase a recipient from a match.
            val verifiedOwn = if (mmsSlots.isEmpty()) emptySet() else repo.verifiedOwnNumbersForRestore()
            val existingMms = NativeMmsRestoreIndex(context, verifiedOwn, mmsSlots) { if (cancelled()) throw Cancelled() }
            val seenArchiveMms = HashSet<Long>()

            val threadIdCache = HashMap<String, Long>()
            fun threadIdFor(addrs: Collection<String>): Long {
                val key = addrs.map { PhoneUtils.normalize(it) }.sorted().joinToString(",")
                return threadIdCache.getOrPut(key) {
                    try {
                        if (addrs.size == 1) Telephony.Threads.getOrCreateThreadId(context, addrs.first())
                        else Telephony.Threads.getOrCreateThreadId(context, addrs.toSet())
                    } catch (_: Exception) { 0L }
                }
            }

            // live progress with an estimate
            var lastReport = 0L
            var currentFile = ""
            fun reportWriting(done: Int, total: Int, force: Boolean = false) {
                val now = System.currentTimeMillis()
                // fewer screen updates (each one is a string
                // build + a post to the main thread)
                // restore speed: at most every 300 ms
                if (!force && now - lastReport < 300) return
                lastReport = now
                var detail = context.getString(
                    com.shomer.messages.R.string.restore_writing_detail, done, total)
                if (currentFile.isNotBlank()) detail += " \u00B7 " + currentFile
                // ONE continuous bar for the whole restore —
                // writing 0-50, rebuilding 50-88, chat summaries 88-94,
                // locks/settings 94-99, 100 only when everything is done
                progress.report((done * 50L / total).toInt().coerceIn(0, 50), detail)
            }

            if (repo.syncSuspended) return Outcome(false, context.getString(
                com.shomer.messages.R.string.restore_already_running))
            repo.syncSuspended = true
            ownsSyncPause = true
            val tStart = System.currentTimeMillis()
            var tPhase1 = tStart
            // app-only knowledge to re-apply after the re-import, keyed by the
            // system row id each message was written to
            data class RFlag(
                val sysId: Long, val isMms: Boolean, val locked: Boolean,
                val status: Int, val rStatuses: String, val dDebug: String
            )
            val flagged = ArrayList<RFlag>()
            data class PendingFlag(val key: RestoreSmsKey, val flag: RFlag)
            val pendingFlags = ArrayList<PendingFlag>()
            fun needsTracking(e: MessageEntity): Boolean =
                e.locked || e.recipientStatuses.isNotBlank() || e.deliveryDebug.isNotBlank() ||
                    e.status == MsgStatus.DELIVERED || e.status == MsgStatus.READ_BY_RECIPIENT ||
                    e.status == MsgStatus.FAILED
            val scheduledLater = ArrayList<RMsg>()
            val total = messages.size.coerceAtLeast(1)
            var done = 0
            data class PendingSms(val key: RestoreSmsKey, val values: android.content.ContentValues)
            val smsBatch = ArrayList<PendingSms>(512)
            fun flushSmsBatch() {
                if (smsBatch.isEmpty()) return
                requireDefaultSmsRole()
                val inserted = try {
                    resolver.bulkInsert(Telephony.Sms.CONTENT_URI,
                        smsBatch.map { it.values }.toTypedArray())
                } catch (_: Exception) {
                    -1
                }
                if (inserted == smsBatch.size) insertedSms += inserted
                if (inserted != smsBatch.size) {
                    requireDefaultSmsRole()
                    // Some providers partially commit before reporting failure.
                    // Re-read the affected date range before inserting any fallback.
                    val present = readSmsKeys(smsBatch.mapTo(HashSet()) { it.key })
                    for (pending in smsBatch) {
                        requireDefaultSmsRole()
                        if (present.add(pending.key) &&
                            resolver.insert(Telephony.Sms.CONTENT_URI, pending.values) == null
                        ) throw RestoreStoreUnavailable()
                        // All these keys were absent immediately before staging this batch.
                        insertedSms++
                    }
                }
                smsBatch.clear()
            }
            fun smsValues(t: String, e: MessageEntity) = android.content.ContentValues().apply {
                put(Telephony.Sms.ADDRESS, t)
                put(Telephony.Sms.BODY, e.body)
                put(Telephony.Sms.DATE, e.date)
                put(Telephony.Sms.DATE_SENT, e.date)
                put(Telephony.Sms.READ, 1)
                put(Telephony.Sms.SEEN, 1)
                put(Telephony.Sms.STATUS, Telephony.Sms.STATUS_NONE)
                put(Telephony.Sms.TYPE,
                    if (e.isMine) Telephony.Sms.MESSAGE_TYPE_SENT
                    else Telephony.Sms.MESSAGE_TYPE_INBOX)
                put(Telephony.Sms.THREAD_ID, threadIdFor(listOf(t)))
            }
            // "Note to self" notes never go into the system SMS
            // store (they were never sent); they are put back in Phase 3
            val notesFromBackup = ArrayList<NotesChat.NoteIn>()
            for (m in messages) {
                if (cancelled()) { stoppedAt = done; break }
                done++
                reportWriting(done, total)
                val e = m.entity
                if (m.oldConvoId in notesOldIds) {
                    // its attachment files were unpacked into tempDir; they are
                    // moved (not copied) into parts/notes/ in Phase 3
                    notesFromBackup.add(NotesChat.NoteIn(e, partsByMsg[m.oldId].orEmpty().map { p ->
                        NotesChat.NotePart(p.mime, p.name, File(stage, File(p.storedName).name))
                    }))
                    continue
                }
                if (e.deletedAt != null) continue                 // bin stays out of the system
                if (RestoreSchedulePolicy.keepsLocal(e.status, e.scheduledAt)) { scheduledLater.add(m); continue }
                val msgParts = partsByMsg[m.oldId].orEmpty()
                // placeholder/blank MMS with no parts must NOT be written: a system
                // MMS row with zero parts crashes some stock apps (Sonim and other
                // old-AOSP messengers choke loading it)
                if (e.isMms && msgParts.isEmpty() &&
                    (e.body.isBlank() || e.body == placeholderBody)) { notRestored++; continue }
                val convoAddrs = convoById[m.oldConvoId]?.entity?.addresses
                    ?.split("|")?.filter { it.isNotBlank() }.orEmpty()

                try {
                    if (!e.isMms) {
                        val targets = smsTargets(m).filter { it.isNotBlank() }
                        if (targets.isEmpty()) { notRestored++; continue }
                        var firstRow = true
                        for (t in targets) {
                            val dupKey = RestoreSmsKey(e.date, t.trim(), e.body, e.isMine)
                            if (!smsSeen.add(dupKey)) continue
                            // restore speed: rows with app-only state
                            // (locked, per-recipient statuses, delivery
                            // trail, Delivered/Read/Failed) used to be
                            // inserted ONE BY ONE to learn their id. Now they
                            // go in the batch too; their ids are looked up
                            // in one query after Phase 1 (date+address+body).
                            if (firstRow && needsTracking(e)) {
                                pendingFlags.add(PendingFlag(dupKey, RFlag(
                                    0L, false, e.locked, e.status,
                                    e.recipientStatuses, e.deliveryDebug)))
                            } else if (e.locked) {
                                // additional fan-out copies of a locked send:
                                // each row's re-imported message keeps the lock
                                pendingFlags.add(PendingFlag(dupKey,
                                    RFlag(0L, false, true, 0, "", "")))
                            }
                            smsBatch.add(PendingSms(dupKey, smsValues(t, e)))
                            firstRow = false
                        }
                    } else {
                        if (!seenArchiveMms.add(m.oldId)) continue
                        val slot = MmsRestoreMatcher.Slot(e.date / 1000, e.isMine)
                        if (existingMms.mayHave(slot)) {
                            val people = MmsRestoreMatcher.people(e.isMine, listOf(e.address),
                                restoreMmsParticipants(e, convoAddrs), verifiedOwn, PhoneUtils::normalize)
                            if (people != null) {
                                val binary = msgParts.map { p ->
                                    val file = File(stage, File(p.storedName).name)
                                    if (!file.isFile) null else file.inputStream().use { input ->
                                        MmsRestoreMatcher.digestPart(input, p.mime, RESTORE_PART_BYTES,
                                            p.size.takeIf { it > 0 }) { if (cancelled()) throw Cancelled() }
                                    }
                                }
                                if (binary.none { it == null }) {
                                    val body = e.body.takeUnless { it == placeholderBody }.orEmpty()
                                    val candidate = MmsRestoreMatcher.content(people, body, binary.filterNotNull())
                                    if (candidate != null && existingMms.take(slot, candidate) != null) continue
                                }
                            }
                        }
                        requireDefaultSmsRole()
                        val sysId = insertSystemMms(context, e, convoAddrs, msgParts, stage, own,
                            ::threadIdFor) { fileName ->
                            currentFile = fileName
                            reportWriting(done, total)
                        }
                        currentFile = ""
                        if (sysId != null) insertedMms++ else notRestored++
                        if (sysId != null && needsTracking(e)) flagged.add(RFlag(
                            sysId, true, e.locked, e.status,
                            e.recipientStatuses, e.deliveryDebug
                        ))
                    }
                } catch (e: RestoreRoleLost) {
                    throw e
                } catch (e: Cancelled) {
                    throw e
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    notRestored++
                }
                if (smsBatch.size >= 500) flushSmsBatch()
            }
            flushSmsBatch()
            requireDefaultSmsRole()
            if (stoppedAt >= 0 || cancelled()) {
                stopNotAllowed()
                repo.syncSuspended = false
                ownsSyncPause = false
                if (insertedSms + insertedMms > 0) repo.importFromTelephony(onProgress = { })
                ChangeBus.ping()
                progress.report(100, null)
                return Outcome(true, context.getString(
                    com.shomer.messages.R.string.restore_cancelled_rows, insertedSms + insertedMms),
                    cancelled = true)
            }
            // The existing rebuild is not interruptible from the progress UI.
            stopNotAllowed()
            reportWriting(total, total, force = true)
            tPhase1 = System.currentTimeMillis()
            // the batched flagged SMS: find their system ids in ONE query
            if (pendingFlags.isNotEmpty()) {
                val minDate = pendingFlags.minOf { it.key.date }
                val maxDate = pendingFlags.maxOf { it.key.date }
                val idsByKey = HashMap<RestoreSmsKey, Long>()
                val flaggedKeys = pendingFlags.mapTo(HashSet()) { it.key }
                try {
                    resolver.query(Telephony.Sms.CONTENT_URI,
                        arrayOf(Telephony.Sms._ID, Telephony.Sms.DATE, Telephony.Sms.ADDRESS,
                            Telephony.Sms.BODY, Telephony.Sms.TYPE),
                        "${Telephony.Sms.DATE} >= ? AND ${Telephony.Sms.DATE} <= ?",
                        arrayOf(minDate.toString(), maxDate.toString()),
                        "${Telephony.Sms._ID} ASC")?.use { c ->
                        while (c.moveToNext()) {
                            val type = c.getInt(4)
                            if (type == Telephony.Sms.MESSAGE_TYPE_DRAFT) continue
                            val k = RestoreSmsKey(c.getLong(1), c.getString(2).orEmpty().trim(),
                                c.getString(3).orEmpty(), type != Telephony.Sms.MESSAGE_TYPE_INBOX)
                            if (k in flaggedKeys) idsByKey[k] = c.getLong(0)
                        }
                    }
                } catch (_: Exception) {}
                // newest rows with that key are the ones just written
                for (pf in pendingFlags.asReversed()) {
                    val id = idsByKey.remove(pf.key) ?: continue
                    flagged.add(pf.flag.copy(sysId = id))
                }
            }

            // Merge the provider into the existing database. Wiping the database also
            // wipes local drafts, marks, unsent messages and schedules, and invalidates IDs.
            progress.report(50, context.getString(com.shomer.messages.R.string.restore_finishing_prep))
            requireDefaultSmsRole()
            repo.syncSuspended = false
            ownsSyncPause = false
            // the copy registry must be live BEFORE the re-import scans the
            // system store: on a same-phone restore the old fan-out rows are
            // still there, and without their entries every broadcast copy
            // becomes a duplicate 1:1 message
            if (restoredRegistry.isNotBlank()) {
                com.shomer.messages.util.BroadcastCopies
                    .restoreMerge(context, restoredRegistry)
            }
            var lastStep = 0L
            repo.importFromTelephony(onProgress = { }) { phase, n, m ->
                val now = System.currentTimeMillis()
                if (now - lastStep < 400 && n < m) return@importFromTelephony
                lastStep = now
                val mm = m.coerceAtLeast(1)
                when (phase) {
                    0 -> progress.report(50, context.getString(
                        com.shomer.messages.R.string.restore_checking_sent, n, m))
                    1 -> progress.report(50 + (n * 38L / mm).toInt().coerceIn(0, 38),
                        context.getString(
                            com.shomer.messages.R.string.restore_rebuilding, n, m))
                    else -> progress.report(88 + (n * 6L / mm).toInt().coerceIn(0, 6),
                        context.getString(
                            com.shomer.messages.R.string.restore_updating_chats, n, m))
                }
            }

            val tPhase2 = System.currentTimeMillis()
            // ---- Phase 3: re-apply what only the app knows ----
            val finishing = context.getString(
                com.shomer.messages.R.string.restore_finishing)
            progress.report(94, finishing)
            var fDone = 0
            // every write below used to be its own database
            // transaction (one disk sync each); now they share ONE
            val privacyChanged = linkedSetOf<Long>()
            repo.db.withTransaction {
            for (f in flagged) {
                fDone++
                if (fDone % 200 == 0) progress.report(94 + fDone * 4 / flagged.size, finishing)
                val row = repo.db.messages().byTelephonyId(f.sysId, f.isMms) ?: continue
                if (f.locked) repo.db.messages().setLocked(row.id, true)
                if (f.rStatuses.isNotBlank()) {
                    repo.db.messages().setRecipientStatuses(row.id, f.rStatuses)
                }
                if (f.dDebug.isNotBlank() && row.deliveryDebug.isBlank()) {
                    repo.db.messages().appendDeliveryDebug(row.id, f.dDebug)
                }
                // the re-import derives Sent from the system box; lift it back
                // to the richer state the backup knew (Delivered / Read /
                // Failed) — only upward from Sent, never stomping anything
                // the re-import itself learned
                if (row.isMine && row.status == MsgStatus.SENT && f.status in intArrayOf(
                        MsgStatus.DELIVERED, MsgStatus.READ_BY_RECIPIENT, MsgStatus.FAILED
                    )
                ) {
                    repo.db.messages().setStatus(row.id, f.status)
                }
            }
            for (m in scheduledLater) {
                val addrs = m.entity.address.split("|").filter { it.isNotBlank() }
                    .ifEmpty { convoById[m.oldConvoId]?.entity?.addresses?.split("|")
                        ?.filter { a -> a.isNotBlank() }.orEmpty() }
                if (addrs.isEmpty() || m.entity.body.isBlank()) { notRestored++; continue }
                val convo = repo.getOrCreateConversation(addrs)
                val existing = repo.db.messages().existsSimilar(
                    convo.id, true, m.entity.body, m.entity.date, m.entity.date)
                if (existing) continue
                // Historical schedules are never live. Preserve the outgoing text in the
                // thread as canceled; sending it later requires an explicit user action.
                repo.db.messages().insert(RestoreSchedulePolicy.paused(m.entity, convo.id))
                if (m.entity.status == MsgStatus.SCHEDULED || m.entity.scheduledAt != null) pausedSchedules++
                repo.refreshConversation(convo.id)
            }
            // Existing local notes were never deleted; merge only archived ones.
            val backupNotesConvo = convos.firstOrNull { NotesChat.isNotes(it.entity) }?.entity
            val phoneNotes = repo.db.conversations().byKey(NotesChat.KEY)
            NotesChat.putBack(context, repo.db, phoneNotes ?: backupNotesConvo, notesFromBackup)
            repo.db.conversations().byKey(NotesChat.KEY)?.let { repo.refreshConversation(it.id) }
            for (c in convos) {
                if (NotesChat.isNotes(c.entity)) continue
                val addrs = c.entity.addresses.split("|").filter { it.isNotBlank() }
                    .filter { PhoneUtils.normalize(it) !in own }
                    .ifEmpty { c.entity.addresses.split("|").filter { it.isNotBlank() } }
                if (addrs.isEmpty()) continue
                val target = repo.findConversationForAddresses(addrs)
                    ?: if (c.entity.draft.isNotBlank()) repo.getOrCreateConversation(addrs) else continue
                val e = c.entity
                val prefs = com.shomer.messages.util.Prefs.get(context)
                val draft = prefs.draft(target.id).ifBlank { target.draft }.ifBlank { e.draft }
                if (draft.isNotBlank() && prefs.draft(target.id).isBlank()) prefs.setDraft(target.id, draft)
                if (e.customName.isNotBlank()) {
                    repo.db.conversations().setCustomName(target.id, e.customName)
                }
                if (e.pinned || e.archived || e.muted || e.notifBlocked || e.hidden ||
                    e.draft.isNotBlank() || e.customTone.isNotBlank() || e.vibrateMode != 0 ||
                    e.groupMode != target.groupMode
                ) {
                    repo.db.conversations().applyRestoredSettings(
                        target.id, e.pinned, e.archived, e.muted, e.notifBlocked,
                        e.hidden, draft, e.customTone, e.vibrateMode, e.groupMode
                    )
                    if (e.hidden || e.notifBlocked) privacyChanged.add(target.id)
                }
            }
            if (keywords2.isNotEmpty()) {
                // v2 backups carry the full entities (sender scope, listed
                // numbers, case sensitivity); the plain-string list is only
                // there for OLD app versions reading this backup
                for (k in keywords2) repo.db.keywords().insert(k)
            } else {
                for (k in keywords) repo.db.keywords().insert(KeywordEntity(keyword = k))
            }
            }   // withTransaction
            for (id in privacyChanged) {
                com.shomer.messages.notify.NotificationHelper.changeVisibility(context, id) {}
            }


            progress.report(98, finishing)
            runCatching {
                val tEnd = System.currentTimeMillis()
                com.shomer.messages.util.DiagLog.log(context, "backup",
                    "restore timing: write ${(tPhase1 - tStart) / 1000.0}s, " +
                        "rebuild ${(tPhase2 - tPhase1) / 1000.0}s, finish ${(tEnd - tPhase2) / 1000.0}s, " +
                        "msgs=${messages.size} flaggedSms=${pendingFlags.size}")
            }
            ChangeBus.ping()

            // settings saved inside the backup (v3+)
            var applied = false
            settings?.let {
                applied = try {
                    com.shomer.messages.util.SettingsBackup.apply(context, it); true
                } catch (_: Exception) { false }
            }
            progress.report(100, null)
            Outcome(true, context.getString(com.shomer.messages.R.string.restore_summary,
                insertedSms + insertedMms, notRestored, pausedSchedules), settingsApplied = applied)
        } catch (_: RestoreRoleLost) {
            restoreRoleRequired(context)
        } catch (_: RestoreStoreUnavailable) {
            Outcome(false, context.getString(com.shomer.messages.R.string.restore_store_unavailable))
        } catch (_: NativeMmsRestoreIndex.StoreUnavailable) {
            Outcome(false, context.getString(com.shomer.messages.R.string.restore_store_unavailable))
        } catch (_: Cancelled) {
            Outcome(true, context.getString(com.shomer.messages.R.string.restore_cancelled_rows,
                insertedSms + insertedMms), cancelled = true)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!canRestoreMessages(context)) restoreRoleRequired(context)
            else Outcome(false, reasonFor(context, e, reading = true))
        } catch (e: OutOfMemoryError) {
            Outcome(false, reasonFor(context, e, reading = true))
        } finally {
            if (ownsSyncPause) repo.syncSuspended = false
            tempDir?.let { runCatching { it.deleteRecursively() } }
        }
    }

    private fun restoreMmsParticipants(e: MessageEntity, convoAddrs: List<String>): List<String> =
        if (e.isMine) e.address.split("|").filter { it.isNotBlank() }.ifEmpty { convoAddrs }
        else convoAddrs.ifEmpty { listOf(e.address) }

    /** Insert an MMS (pdu + addr rows + parts) into the system store.
     *  The addr rows are written the way our importer expects, so re-import
     *  groups everything correctly. Returns the new system id. */
    private fun insertSystemMms(
        context: Context,
        e: MessageEntity,
        convoAddrs: List<String>,
        msgParts: List<RestorePart>,
        tempDir: File,
        own: Set<String>,
        threadIdFor: (Collection<String>) -> Long,
        onFile: (String) -> Unit
    ): Long? {
        val resolver = context.contentResolver
        val dateSec = e.date / 1000

        val participants = restoreMmsParticipants(e, convoAddrs)
        val threadAddrs = participants.filter { PhoneUtils.normalize(it) !in own }.ifEmpty { participants }

        // column set mirrors what long-standing restore tools write, so strict
        // stock messengers (old-AOSP derivatives like Sonim's) accept the rows
        val v = android.content.ContentValues().apply {
            put(Telephony.Mms.DATE, dateSec)
            put(Telephony.Mms.DATE_SENT, dateSec)
            put(Telephony.Mms.MESSAGE_BOX,
                if (e.isMine) Telephony.Mms.MESSAGE_BOX_SENT else Telephony.Mms.MESSAGE_BOX_INBOX)
            put(Telephony.Mms.READ, 1)
            put(Telephony.Mms.SEEN, 1)
            put(Telephony.Mms.MESSAGE_TYPE, if (e.isMine) 128 else 132)
            put(Telephony.Mms.MMS_VERSION, 18)
            put(Telephony.Mms.CONTENT_TYPE, "application/vnd.wap.multipart.related")
            put(Telephony.Mms.MESSAGE_CLASS, "personal")
            put(Telephony.Mms.PRIORITY, 129)
            put(Telephony.Mms.READ_REPORT, 129)
            put(Telephony.Mms.DELIVERY_REPORT, 129)
            put(Telephony.Mms.MESSAGE_ID, "R$dateSec${(1000..9999).random()}")
            put(Telephony.Mms.TRANSACTION_ID, "T$dateSec${(1000..9999).random()}")
            put(Telephony.Mms.TEXT_ONLY, if (msgParts.isEmpty()) 1 else 0)
            put(Telephony.Mms.THREAD_ID, threadIdFor(threadAddrs))
        }
        val mmsUri = resolver.insert(Telephony.Mms.CONTENT_URI, v) ?: return null
        val sysId = mmsUri.lastPathSegment?.toLongOrNull() ?: run {
            runCatching { resolver.delete(mmsUri, null, null) }
            return null
        }

        try {
            fun addr(address: String, type: Int) {
                require(address.isNotBlank())
                checkNotNull(resolver.insert(Uri.parse("content://mms/$sysId/addr"),
                    android.content.ContentValues().apply {
                        put("address", address)
                        put("type", type)
                        put("charset", 106)
                    }))
            }
            if (e.isMine) {
                addr(own.firstOrNull() ?: "insert-address-token", 137)
                check(threadAddrs.isNotEmpty())
                threadAddrs.forEach { addr(it, 151) }
            } else {
                addr(e.address, 137)
                threadAddrs.filter { PhoneUtils.normalize(it) != PhoneUtils.normalize(e.address) }
                    .forEach { addr(it, 151) }
            }

            val placeholder = context.getString(com.shomer.messages.R.string.mms_not_downloaded)
            if (e.body.isNotBlank() && e.body != placeholder) {
                checkNotNull(resolver.insert(Uri.parse("content://mms/$sysId/part"),
                    android.content.ContentValues().apply {
                        put("mid", sysId)
                        put("ct", "text/plain")
                        put("text", e.body)
                        put("chset", 106)
                    }))
            }
            for (p in msgParts) {
                onFile(p.name)
                val src = File(tempDir, File(p.storedName).name)
                check(src.isFile && src.length() > 0 && (p.size <= 0L || p.size == src.length()))
                val partUri = checkNotNull(resolver.insert(Uri.parse("content://mms/$sysId/part"),
                    android.content.ContentValues().apply {
                        put("mid", sysId)
                        put("ct", p.mime)
                        put("name", p.name)
                        put("cl", p.name)
                    }))
                checkNotNull(resolver.openOutputStream(partUri)).use { out ->
                    src.inputStream().use { it.copyTo(out) }
                }
            }
        } catch (e: Throwable) {
            // Best effort rollback of only the row this restore just created.
            runCatching { resolver.delete(mmsUri, null, null) }
            if (e is Error || e is kotlinx.coroutines.CancellationException) throw e
            return null
        }
        return sysId
    }


    /** JsonWriter/JsonReader close their stream; these keep the zip stream open across entries. */
    private class NonClosingOutputStream(private val inner: java.io.OutputStream) : java.io.OutputStream() {
        override fun write(b: Int) = inner.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = inner.write(b, off, len)
        override fun flush() = inner.flush()
        override fun close() { inner.flush() }
    }


}
