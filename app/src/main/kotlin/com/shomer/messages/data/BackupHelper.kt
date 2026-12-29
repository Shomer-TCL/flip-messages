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
    // v4: preserve draft snapshots/files and independent READ/SEEN flags.
    // Older readers still see plain draft text and ignore new fields and entries.
    const val VERSION = 4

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

    private fun archiveEntryLimit(name: String): Long = when {
        name == "data.json" -> RESTORE_JSON_BYTES
        name.startsWith("parts/") -> RESTORE_PART_BYTES
        name.startsWith(DraftBackup.ENTRY_PREFIX) -> DraftBackup.MAX_FILE_BYTES
        else -> RESTORE_SMALL_ENTRY_BYTES
    }
    private const val RESTORE_FREE_RESERVE = 16L * 1024 * 1024
    private val restoreGate = RestoreGate()

    private class IncompleteLiveMms : java.io.IOException()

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
            t is RestoreArchiveGraph.Changed -> com.shomer.messages.R.string.backup_changed_retry
            t is IncompleteLiveMms -> com.shomer.messages.R.string.backup_incomplete_mms
            t is MissingMessageAttachment -> com.shomer.messages.R.string.backup_missing_attachment
            t is DraftBackup.Incomplete -> com.shomer.messages.R.string.backup_missing_draft_attachment
            t is com.shomer.messages.util.SettingsArchivePolicy.Invalid ->
                com.shomer.messages.R.string.restore_settings_invalid
            t is com.shomer.messages.util.SettingsBackup.SaveFailed ->
                com.shomer.messages.R.string.restore_settings_write_failed
            t is RestoreTooLarge -> if (reading) com.shomer.messages.R.string.restore_archive_too_large
                else com.shomer.messages.R.string.backup_archive_too_large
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
            val savedName = nd.publish()
            Outcome(true, context.getString(
                com.shomer.messages.R.string.settings_saved_to, "${nd.label}/$savedName"))
        } catch (e: Exception) {
            nd?.discard?.invoke()
            Outcome(false, reasonFor(context, e, reading = false))
        } catch (e: OutOfMemoryError) {
            nd?.discard?.invoke()
            Outcome(false, reasonFor(context, e, reading = false))
        }
    }

    /** Applies a picked settings file (.json, or a backup .zip with settings inside). */
    fun restoreSettings(context: Context, uri: Uri, deferAppearanceRefresh: Boolean = false): Outcome {
        if (!restoreGate.enter()) return Outcome(false, context.getString(
            com.shomer.messages.R.string.restore_already_running))
        return try {
            val parsed = com.shomer.messages.util.SettingsBackup.readFromUri(context, uri)
                ?: return Outcome(false, context.getString(
                    com.shomer.messages.R.string.err_not_settings_file))
            val result = com.shomer.messages.util.SettingsBackup.apply(context, parsed, deferAppearanceRefresh)
            val note = if (result.protected > 0) context.getString(
                if (result.applied > 0) com.shomer.messages.R.string.restore_settings_applied_safe
                else com.shomer.messages.R.string.restore_settings_only_protected
            ) else null
            Outcome(true, note, settingsApplied = result.applied > 0)
        } catch (e: Exception) {
            Outcome(false, reasonFor(context, e, reading = true))
        } catch (e: OutOfMemoryError) {
            Outcome(false, reasonFor(context, e, reading = true))
        } finally {
            restoreGate.leave()
        }
    }

    // ---------------------------------------------------------------- export

    // There is deliberately no arbitrary URI writer. A SAF result can point
    // at an existing document and providers do not guarantee atomic replace.
    // Exports use exportToDownloads/openNew, which publishes a new version.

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
            val savedName = nd.publish()
            Outcome(true, context.getString(
                com.shomer.messages.R.string.backup_saved_to, "${nd.label}/$savedName"))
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

    private fun smsRestoreTargets(message: MessageEntity, fallbackAddresses: String?): List<String> =
        if (!message.isMine) listOf(message.address)
        else message.address.split("|", limit = 129).filter { it.isNotBlank() }.ifEmpty {
            fallbackAddresses?.split("|", limit = 129)?.filter { it.isNotBlank() }.orEmpty()
        }

    private fun accountSmsTargets(soFar: Int, targets: List<String>): Int {
        if (targets.size > 128 || soFar + targets.size > 120_000) throw RestoreTooLarge()
        return soFar + targets.size
    }

    /** Streams the backup: messages / parts / elements are read in pages of
     *  [PAGE] rows and written straight into the zip with JsonWriter, so even
     *  a huge history never sits in memory at once. Throws on failure. */
    private suspend fun exportToStream(
        context: Context, rawOut: java.io.OutputStream, content: Content,
        progress: Progress = Progress { _, _ -> }
    ) {
        ZipOutputStream(rawOut.buffered(64 * 1024)).use { zip ->
            writeArchive(context, content, progress, zip)
        }
    }

    private suspend fun writeArchive(
        context: Context, content: Content, progress: Progress, zip: ZipOutputStream
    ) {
        val repo = Repo.get(context)
        progress.report(-1, null)
        val convos = repo.db.conversations().all()           // small: one row per chat
        val conversationsById = convos.associateBy { it.id }
        val writtenMessageIds = HashSet<Long>()
        val keywords = repo.db.keywords().all()
        val prefs = com.shomer.messages.util.Prefs.get(context)
        val archivedDrafts = HashMap<Long, DraftBackup.Export>()
        var draftBytes = 0L
        fun captureDraft(id: Long): DraftBackup.Snapshot {
            if (content != Content.ALL) return DraftBackup.Snapshot()
            val stored = prefs.storedDraft(id).let { state ->
                if (id != com.shomer.messages.ui.NEW_DRAFT_ID || !state.hasContent ||
                    state.recipients != null || state.generation != 0L) state
                else {
                    // Legacy New Message drafts kept the committed recipients
                    // and group mode in their own prefs file.
                    val legacy = context.getSharedPreferences("new_message_draft", Context.MODE_PRIVATE)
                    state.copy(recipients = legacy.getString("recipients", "").orEmpty(),
                        groupMode = legacy.getInt("group_mode", GroupMode.BROADCAST))
                }
            }
            val export = DraftBackup.capture(context, stored)
            if (export.draft.hasContent) {
                draftBytes += export.draft.attachments.sumOf { it.size }
                if (draftBytes > 256L * 1024 * 1024) throw RestoreTooLarge()
                archivedDrafts[id] = export
            }
            return export.draft
        }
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

        val budget = RestoreBudget()
        fun openEntry(name: String): java.io.OutputStream {
            val out = budget.entryOutput(zip, archiveEntryLimit(name))
            zip.putNextEntry(ZipEntry(name))
            return out
        }

        // ---- manifest.json (new in v3; old readers ignore it) ----
        val manifest = openEntry("manifest.json")
        JsonWriter(OutputStreamWriter(manifest, Charsets.UTF_8)).apply {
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
        val data = openEntry("data.json")
        val w = JsonWriter(java.io.BufferedWriter(
            OutputStreamWriter(data, Charsets.UTF_8), 32 * 1024))
        w.beginObject()
        w.name("version").value(VERSION.toLong())
        w.name("content").value(content.id)

        w.name("conversations").beginArray()
        for (c in convos) {
            budget.record()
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
            val draft = captureDraft(c.id)
            w.name("draft").value(draft.text)
            // An explicit empty snapshot prevents an inbox-preview placeholder
            // from being treated as a draft by a current reader.
            w.name("draftSnapshot")
            budget.record() // reader counts even an explicit empty snapshot
            for (part in draft.attachments) budget.record()
            DraftBackup.write(w, draft)
            w.name("customTone").value(c.customTone)
            w.name("vibrateMode").value(c.vibrateMode.toLong())
            w.endObject()
            tick()
        }
        w.endArray()

        val newDraft = captureDraft(com.shomer.messages.ui.NEW_DRAFT_ID)
        if (newDraft.hasContent) {
            w.name("newDraft")
            budget.record()
            for (part in newDraft.attachments) budget.record()
            DraftBackup.write(w, newDraft)
        }
        w.name("messages").beginArray()
        var lastId = 0L
        var smsOccurrences = 0
        while (true) {
            val page = when (content) {
                Content.ALL -> repo.db.messages().pageAfter(lastId, PAGE)
                Content.SMS -> repo.db.messages().pageAfterOfKind(lastId, false, PAGE)
                Content.MMS -> repo.db.messages().pageAfterOfKind(lastId, true, PAGE)
            }
            if (page.isEmpty()) break
            // The placeholder may look like a complete text-only MMS, but
            // its parts have not all been verified. Discard the staging zip.
            if (page.any { it.mmsIncomplete }) throw IncompleteLiveMms()
            val pageSeen = ProviderMessageIdentity.backupSeen(context, page)
            for (m in page) {
                // Do not publish an archive the reader would reject if a new
                // conversation arrived after the conversation list was captured.
                val chat = conversationsById[m.convoId]
                if (chat == null || !writtenMessageIds.add(m.id)) {
                    throw RestoreArchiveGraph.Changed()
                }
                if (writtenMessageIds.size > RestoreArchiveGraph.MAX_MESSAGES) throw RestoreTooLarge()
                budget.record()
                if (!m.isMms && m.deletedAt == null && !NotesChat.isNotes(chat) &&
                    !RestoreSchedulePolicy.keepsLocal(m.status, m.scheduledAt)) {
                    smsOccurrences = accountSmsTargets(smsOccurrences, smsRestoreTargets(m, chat.addresses))
                }
                w.beginObject()
                w.name("id").value(m.id)
                w.name("convoId").value(m.convoId)
                w.name("address").value(m.address)
                w.name("body").value(if (MmsStub.isStub(m.body)) MmsStub.pendingBody() else m.body)
                w.name("date").value(m.date)
                w.name("isMine").value(m.isMine)
                w.name("status").value(m.status.toLong())
                w.name("read").value(m.read)
                pageSeen[m.id]?.let { w.name("seen").value(it) }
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
                    if (p.messageId !in writtenMessageIds) continue
                    budget.record()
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
        for (k in keywords) { budget.record(); w.value(k.keyword) }
        w.endArray()

        // the full keyword entities: sender scope mode, listed
        // numbers, case sensitivity (lost by the legacy format)
        w.name("keywords2").beginArray()
        for (k in keywords) {
            budget.record()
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
        val settings = openEntry(com.shomer.messages.util.SettingsBackup.ZIP_ENTRY)
        com.shomer.messages.util.SettingsBackup.write(context, settings)
        zip.closeEntry()

        // ---- attachment files (second paged pass over parts) ----
        if (content != Content.SMS) {
            lastId = 0L
            while (true) {
                val page = repo.db.parts().pageAfter(lastId, PAGE)
                if (page.isEmpty()) break
                for (p in page) {
                    tick()
                    if (p.messageId !in writtenMessageIds) continue
                    val name = AttachmentCompleteness.archiveEntry(p.id, File(p.filePath).name)
                    progress.report((done * 100L / total).toInt().coerceAtMost(100), p.fileName)
                    val attachment = openEntry("parts/$name")
                    val actual = repo.writeCompleteAttachment(p, attachment)
                    if (p.size > 0 && p.size != actual) throw MissingMessageAttachment()
                    recordPart(writtenParts, p, name)
                    zip.closeEntry()
                }
                lastId = page.last().id
                if (page.size < PAGE) break
            }
        }
        if (!declaredParts.digest().contentEquals(writtenParts.digest())) throw MissingMessageAttachment()
        for (export in archivedDrafts.values) {
            for ((part, source) in export.draft.attachments.zip(export.sources)) {
                progress.report((done * 100L / total).toInt().coerceAtMost(100), part.name)
                val attachment = openEntry(DraftBackup.ENTRY_PREFIX + part.entry)
                val owned = com.shomer.messages.ui.ComposeAttachments.ownedPart(context, source.path)
                    ?: throw DraftBackup.Incomplete()
                DraftBackup.writeFile(owned, attachment, part.size)
                zip.closeEntry()
            }
        }
        zip.finish()
        zip.flush()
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
        val restoreOwner = Any()
        var ownsSyncPause = false
        var insertedSms = 0
        var insertedMms = 0
        var notRestored = 0
        var pausedSchedules = 0
        var settings: com.shomer.messages.util.SettingsBackup.Parsed? = null
        var settingsPresent = false
        val flagged = ArrayList<RestoreFlag>()
        var content = Content.ALL
        return try {
            progress.report(-1, null)
            data class RConvo(val oldId: Long, val entity: ConversationEntity, val draft: DraftBackup.Snapshot,
                              val hasTypedDraft: Boolean)
            data class RMsg(val oldId: Long, val oldConvoId: Long, val entity: MessageEntity, val flags: RestoreReadFlags)
            var newDraft: DraftBackup.Snapshot? = null
            var draftsRestored = 0
            var existingDraftsKept = 0
            var draftsNotRestored = 0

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
            val draftStage = File(stage, "drafts")
            if (!draftStage.mkdir()) throw java.io.IOException("cannot stage drafts")
            val budget = RestoreBudget(checkCancelled = { if (cancelled()) throw Cancelled() })
            var sawData = false
            val archiveSections = HashSet<String>()

            context.contentResolver.openInputStream(uri)?.use { raw ->
                ZipInputStream(raw.buffered()).use { zip ->
                    var entry: ZipEntry? = zip.nextEntry
                    while (entry != null) {
                        if (cancelled()) throw Cancelled()
                        val name = entry.name
                        val expanded = budget.entry(zip, archiveEntryLimit(name))
                        if (name == "data.json") {
                            if (sawData) throw java.util.zip.ZipException("duplicate message data")
                            sawData = true
                            val r = JsonReader(InputStreamReader(expanded, Charsets.UTF_8))
                            r.beginObject()
                            while (r.hasNext()) {
                                val section = r.nextName()
                                if (section in RestoreArchiveGraph.identitySections && !archiveSections.add(section)) {
                                    throw java.util.zip.ZipException("duplicate backup section")
                                }
                                when (section) {
                                    "conversations" -> {
                                        r.beginArray()
                                        while (r.hasNext()) {
                                            budget.record()
                                            var id: Long? = null; var key = ""; var addrs = ""; var names = ""
                                            var photo = ""; var isGroup = false; var mode = 0
                                            var snippet = ""; var sDate = 0L; var sMine = false; var unread = 0
                                            var pinned = false; var archived = false; var muted = false
                                            var nBlocked = false; var hidden = false; var draft = ""
                                            var tone = ""; var vibMode = 0; var customName = ""
                                            var snapshot: DraftBackup.Snapshot? = null
                                            r.beginObject()
                                            while (r.hasNext()) when (r.nextName()) {
                                                "id" -> id = RestoreArchiveGraph.positiveId(id, r.nextLong())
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
                                                "draftSnapshot" -> {
                                                    if (snapshot != null) throw java.util.zip.ZipException("duplicate draft snapshot")
                                                    snapshot = DraftBackup.read(r, budget)
                                                }
                                                "customTone" -> tone = r.nextString()
                                                "vibrateMode" -> vibMode = r.nextInt()
                                                "customName" -> customName = r.nextString()
                                                else -> r.skipValue()
                                            }
                                            r.endObject()
                                            convos.add(RConvo(RestoreArchiveGraph.requiredId(id), ConversationEntity(
                                                convoKey = key, addresses = addrs, cachedNames = names,
                                                cachedPhotoUri = photo, isGroup = isGroup, groupMode = mode,
                                                customName = customName,
                                                snippet = snippet, snippetDate = sDate, snippetIsMine = sMine,
                                                unreadCount = unread, pinned = pinned, archived = archived,
                                                muted = muted, notifBlocked = nBlocked, hidden = hidden, draft = draft,
                                                customTone = tone, vibrateMode = vibMode
                                            ), snapshot ?: DraftBackup.Snapshot(text = draft), snapshot != null))
                                        }
                                        r.endArray()
                                    }
                                    "newDraft" -> {
                                        if (newDraft != null) throw java.util.zip.ZipException("duplicate new message draft")
                                        newDraft = DraftBackup.read(r, budget)
                                    }
                                    "messages" -> {
                                        r.beginArray()
                                        while (r.hasNext()) {
                                            budget.record()
                                            var id: Long? = null; var convoId: Long? = null; var address = ""; var body = ""
                                            var date = 0L; var isMine = false; var status = 0; var read = true
                                            var locked = false; var deletedAt: Long? = null; var isMms = false
                                            var subId = -1; var scheduledAt: Long? = null; var blocked = false
                                            var rStatuses = ""; var extracted = true
                                            var dDebug = ""
                                            var seen: Boolean? = null
                                            r.beginObject()
                                            while (r.hasNext()) when (r.nextName()) {
                                                "id" -> id = RestoreArchiveGraph.positiveId(id, r.nextLong())
                                                "convoId" -> convoId = RestoreArchiveGraph.positiveId(convoId, r.nextLong())
                                                "address" -> address = r.nextString()
                                                "body" -> body = r.nextString()
                                                "date" -> date = r.nextLong()
                                                "isMine" -> isMine = r.nextBoolean()
                                                "status" -> status = r.nextInt()
                                                "read" -> read = r.nextBoolean()
                                                "seen" -> seen = r.nextBoolean()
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
                                            messages.add(RMsg(RestoreArchiveGraph.requiredId(id),
                                                RestoreArchiveGraph.requiredId(convoId), MessageEntity(
                                                convoId = 0, address = address, body = body, date = date,
                                                isMine = isMine, status = status, read = read, locked = locked,
                                                deletedAt = deletedAt, isMms = isMms, subId = subId,
                                                scheduledAt = scheduledAt, blockedByKeyword = blocked,
                                                recipientStatuses = rStatuses, deliveryDebug = dDebug,
                                                elementsExtracted = extracted
                                            ), RestoreReadFlags.archived(read, seen)))
                                        }
                                        r.endArray()
                                    }
                                    "parts" -> {
                                        r.beginArray()
                                        while (r.hasNext()) {
                                            budget.record()
                                            var mid: Long? = null; var mime = ""; var name = ""; var stored: String? = null; var size: Long? = null
                                            r.beginObject()
                                            while (r.hasNext()) when (r.nextName()) {
                                                "messageId" -> mid = RestoreArchiveGraph.positiveId(mid, r.nextLong())
                                                "mimeType" -> mime = r.nextString()
                                                "fileName" -> name = r.nextString()
                                                "storedName" -> {
                                                    if (stored != null) throw java.util.zip.ZipException("duplicate part file key")
                                                    stored = r.nextString()
                                                }
                                                "size" -> {
                                                    if (size != null) throw java.util.zip.ZipException("duplicate part file size")
                                                    size = r.nextLong()
                                                }
                                                else -> r.skipValue()
                                            }
                                            r.endObject()
                                            parts.add(RestorePart(RestoreArchiveGraph.requiredId(mid), mime, name,
                                                stored ?: throw java.util.zip.ZipException("missing part file key"), size ?: 0L))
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
                            // Small file; a bad one must not stop message restore.
                            settingsPresent = true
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
                        } else if ((name.startsWith("parts/") || name.startsWith(DraftBackup.ENTRY_PREFIX)) &&
                            !entry.isDirectory
                        ) {
                            val isDraft = name.startsWith(DraftBackup.ENTRY_PREFIX)
                            val safe = File(name).name
                            val prefix = if (isDraft) DraftBackup.ENTRY_PREFIX else "parts/"
                            if (safe.isBlank() || safe == "." || safe == ".." || safe != name.removePrefix(prefix) ||
                                (isDraft && !DraftBackup.validKey(safe))) {
                                throw java.util.zip.ZipException("invalid part name")
                            }
                            val output = File(if (isDraft) draftStage else stage, safe)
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
            if (convos.isEmpty() && messages.isEmpty() && newDraft?.hasContent != true) {
                return Outcome(false, context.getString(com.shomer.messages.R.string.err_empty_backup))
            }
            // Validate every declared file before any native or Room write.
            RestoreArchiveGraph.validate(convos.asSequence().map { it.oldId },
                messages.asSequence().map { it.oldId to it.oldConvoId },
                parts.asSequence().map { RestoreArchiveGraph.Part(it.oldMessageId, it.storedName, it.size) },
                stagedSize = { key -> File(stage, key).takeIf { it.isFile }?.length() },
                cancelled = { if (cancelled()) throw Cancelled() })
            // Malformed draft data is not an excuse to silently restore text only.
            val draftEntries = HashSet<String>()
            for (draft in convos.asSequence().map { it.draft } + listOfNotNull(newDraft).asSequence()) {
                if (draft.attachments.any { !draftEntries.add(it.entry) } ||
                    !DraftBackup.stagedFilesPresent(draft, draftStage)) {
                    throw java.util.zip.ZipException("missing, duplicate, or incomplete draft attachment")
                }
            }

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

            data class NativeSms(
                val id: Long, val key: RestoreSmsKey, val flags: RestoreReadFlags, val type: Int
            )
            fun forEachNativeSms(
                candidates: Set<RestoreSmsKey>, afterId: Long? = null, visit: (NativeSms) -> Unit
            ) {
                if (candidates.isEmpty()) return
                val from = candidates.minOf { it.date }
                val to = candidates.maxOf { it.date }
                val where = "${Telephony.Sms.DATE} >= ? AND ${Telephony.Sms.DATE} <= ?"
                val dates = arrayOf(from.toString(), to.toString())
                val cursor = resolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(Telephony.Sms._ID, Telephony.Sms.DATE, Telephony.Sms.ADDRESS,
                        Telephony.Sms.BODY, Telephony.Sms.TYPE, Telephony.Sms.READ, Telephony.Sms.SEEN),
                    if (afterId == null) where else "$where AND ${Telephony.Sms._ID} > ?",
                    if (afterId == null) dates else dates + afterId.toString(),
                    "${Telephony.Sms._ID} ASC"
                ) ?: throw RestoreStoreUnavailable()
                cursor.use { c ->
                    while (c.moveToNext()) {
                        if (afterId == null && cancelled()) throw Cancelled()
                        val type = c.getInt(4)
                        if (type != Telephony.Sms.MESSAGE_TYPE_INBOX &&
                            type != Telephony.Sms.MESSAGE_TYPE_SENT && type != Telephony.Sms.MESSAGE_TYPE_FAILED
                        ) continue
                        val address = c.getString(2)?.trim()?.takeIf(String::isNotEmpty) ?: continue
                        val body = c.getString(3) ?: continue
                        val key = RestoreSmsKey(c.getLong(1), address, body, type != Telephony.Sms.MESSAGE_TYPE_INBOX)
                        if (key in candidates) visit(NativeSms(c.getLong(0), key,
                            RestoreReadFlags(c.getInt(5) != 0, c.getInt(6) != 0), type))
                    }
                }
            }

            // If Android's provider cannot be read, do not guess it is empty.
            requireDefaultSmsRole()
            val notesOldIds = convos.filter { NotesChat.isNotes(it.entity) }.mapTo(HashSet()) { it.oldId }
            fun smsTargets(m: RMsg): List<String> =
                smsRestoreTargets(m.entity, convoById[m.oldConvoId]?.entity?.addresses)
            val expectedSms = HashMap<RestoreSmsKey, IntArray>()
            val archiveSmsIds = HashSet<Long>()
            var smsOccurrences = 0
            for (m in messages) {
                val e = m.entity
                if (e.isMms || e.deletedAt != null || m.oldConvoId in notesOldIds ||
                    RestoreSchedulePolicy.keepsLocal(e.status, e.scheduledAt) ||
                    (m.oldId > 0 && !archiveSmsIds.add(m.oldId))) continue
                val targets = smsTargets(m)
                smsOccurrences = accountSmsTargets(smsOccurrences, targets)
                for (address in targets) {
                    val key = RestoreSmsKey(e.date, address.trim(), e.body, e.isMine)
                    RestoreSmsInventory.count(expectedSms.getOrPut(key) { IntArray(4) }, m.flags)
                }
            }
            archiveSmsIds.clear()
            val smsInventory = RestoreSmsInventory(expectedSms)
            val lateSms = LateSmsRestoreStock()
            fun smsHighWater(): Long = resolver.query(
                Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms._ID), null, null,
                "${Telephony.Sms._ID} DESC"
            )?.use { if (it.moveToFirst()) it.getLong(0) else 0L } ?: throw RestoreStoreUnavailable()
            val singletonNativeSms = HashMap<RestoreSmsKey, Long>()
            // From the native duplicate inventory through final metadata, no observer
            // may move the view of the provider or run automatic retention.
            repo.beginPhoneRestore(restoreOwner)
            ownsSyncPause = true
            if (cancelled()) throw Cancelled()
            requireDefaultSmsRole()
            val smsSnapshotId = if (expectedSms.isEmpty()) 0L else smsHighWater()
            forEachNativeSms(expectedSms.keys) {
                if (it.id > smsSnapshotId) lateSms.exclude(it.id)
                smsInventory.addNative(it.key, it.flags)
                if (expectedSms[it.key]?.sum() == 1) {
                    singletonNativeSms[it.key] = if (it.key in singletonNativeSms) -1L else it.id
                }
            }
            expectedSms.clear()
            // Date and direction only narrow the candidates. Unreadable or
            // incomplete phone rows never count as copies of a backup message.
            val mmsSlots = messages.asSequence().map { it.entity }.filter {
                it.isMms && it.deletedAt == null && !RestoreSchedulePolicy.keepsLocal(it.status, it.scheduledAt)
            }.map { MmsRestoreMatcher.Slot(it.date / 1000, it.isMine) }.groupingBy { it }.eachCount()
            // Guessed/learned numbers remain compatible with the legacy writer,
            // but are never enough evidence to erase a recipient from a match.
            val verifiedOwn = if (mmsSlots.isEmpty()) emptySet() else repo.verifiedOwnNumbersForRestore()
            val existingMms = NativeMmsRestoreIndex(context, verifiedOwn, mmsSlots.keys) { if (cancelled()) throw Cancelled() }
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

            val tStart = System.currentTimeMillis()
            var tPhase1 = tStart
            // app-only knowledge to re-apply after the re-import, keyed by the
            // system row id each message was written to
            fun track(
                id: Long, isMms: Boolean, mine: Boolean, flags: RestoreMetadataPolicy.Archived,
                newInsert: Boolean, lockAllowed: Boolean, smsKey: RestoreSmsKey? = null,
                expectedFingerprint: String? = null
            ) {
                if (!flags.useful) return
                val native = ProviderMessageIdentity.read(context, isMms, id) ?: return
                if (!native.canDelete || native.isIncoming == mine ||
                    (expectedFingerprint != null && expectedFingerprint != native.fingerprint)) return
                if (smsKey != null && (native.cells["date"]?.toLongOrNull() != smsKey.date ||
                        native.cells["address"].orEmpty().trim() != smsKey.address ||
                        native.cells["body"].orEmpty() != smsKey.body)) return
                flagged.add(RestoreFlag(id, isMms, native.fingerprint, flags, lockAllowed, newInsert))
            }
            fun archived(e: MessageEntity) =
                RestoreMetadataPolicy.Archived(e.locked, e.status, e.recipientStatuses, e.deliveryDebug)
            val scheduledLater = ArrayList<RMsg>()
            val total = messages.size.coerceAtLeast(1)
            var done = 0
            data class PendingSms(
                val key: RestoreSmsKey, val flags: RestoreReadFlags,
                val values: android.content.ContentValues
            )
            val smsBatch = ArrayList<PendingSms>(100)
            // Count each live row at most once, never re-use a row created by
            // restore. Recheck exact address/body/time/direction AND flags for
            // late arrivals. A different flag state isn't enough to consume a
            // new arrival ahead of another archived occurrence.
            fun withoutLateSms(pending: List<PendingSms>): List<PendingSms> {
                val stock = lateSms.newScan()
                forEachNativeSms(pending.mapTo(HashSet()) { it.key }, afterId = smsSnapshotId) { row ->
                    if (row.type != Telephony.Sms.MESSAGE_TYPE_FAILED) stock.offer(row.id, row.key, row.flags)
                }
                return pending.filterNot { stock.take(it.key, it.flags) }
            }
            fun nativeFlags(uri: Uri): RestoreReadFlags? = resolver.query(uri,
                arrayOf("read", "seen"), null, null, null)?.use {
                    if (it.moveToFirst()) RestoreReadFlags(it.getInt(0) != 0, it.getInt(1) != 0) else null
                }
            fun insertSingleSms(pending: PendingSms): Long? {
                val uri = resolver.insert(Telephony.Sms.CONTENT_URI, pending.values)
                    ?: return null
                val id = uri.lastPathSegment?.toLongOrNull() ?: throw RestoreStoreUnavailable()
                lateSms.exclude(id)
                if (nativeFlags(uri) != pending.flags) notRestored++
                return id
            }
            suspend fun flushSmsBatch() {
                if (smsBatch.isEmpty()) return
                repo.withRestoreSmsWrite {
                    requireDefaultSmsRole()
                    // Gate only one small batch against the in-app live SMS
                    // receiver; the rest of restore never holds this lock.
                    if (cancelled()) throw Cancelled()
                    val pendingBatch = withoutLateSms(smsBatch)
                    val before = smsHighWater()
                    if (pendingBatch.isEmpty()) return@withRestoreSmsWrite
                    val reported = try {
                        resolver.bulkInsert(Telephony.Sms.CONTENT_URI, pendingBatch.map { it.values }.toTypedArray())
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // A provider can commit part of a batch and then throw.
                        -1
                    }
                    requireDefaultSmsRole()
                    val keys = pendingBatch.mapTo(HashSet()) { it.key }
                    val newRows = HashMap<RestoreSmsKey, MutableList<NativeSms>>()
                    forEachNativeSms(keys, afterId = before) { row ->
                        lateSms.exclude(row.id)
                        newRows.getOrPut(row.key) { ArrayList() }.add(row)
                    }
                    if (reported > newRows.values.sumOf { it.size }) {
                        // A provider transformed rows we cannot identify. Do
                        // not retry, which could duplicate committed messages.
                        throw RestoreStoreUnavailable()
                    }
                    val linked = pendingBatch.map { pending ->
                        val rows = newRows[pending.key]
                        val matching = rows?.indexOfFirst { it.flags == pending.flags } ?: -1
                        if (matching < 0) null else rows?.removeAt(matching)
                    }
                    for ((i, pending) in pendingBatch.withIndex()) {
                        requireDefaultSmsRole()
                        val row = linked[i] ?: newRows[pending.key]?.let {
                            if (it.isEmpty()) null else it.removeAt(0)
                        }
                        if (row != null) {
                            if (row.flags != pending.flags) notRestored++
                            insertedSms++
                        } else if (insertSingleSms(pending) == null) {
                            notRestored++
                        } else {
                            insertedSms++
                        }
                    }
                }
                smsBatch.clear()
            }
            fun smsValues(t: String, e: MessageEntity, flags: RestoreReadFlags) = android.content.ContentValues().apply {
                put(Telephony.Sms.ADDRESS, t)
                put(Telephony.Sms.BODY, e.body)
                put(Telephony.Sms.DATE, e.date)
                put(Telephony.Sms.DATE_SENT, e.date)
                put(Telephony.Sms.READ, if (flags.read) 1 else 0)
                put(Telephony.Sms.SEEN, if (flags.seen) 1 else 0)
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
                    // Phase 3 verifies staged files before adopting private copies.
                    notesFromBackup.add(NotesChat.NoteIn(e, partsByMsg[m.oldId].orEmpty().map { p ->
                        NotesChat.NotePart(p.mime, p.name, File(stage, File(p.storedName).name), expectedSize = p.size)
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
                    (e.body.isBlank() || e.body == placeholderBody || MmsStub.isStub(e.body))) { notRestored++; continue }
                val convoAddrs = convoById[m.oldConvoId]?.entity?.addresses
                    ?.split("|")?.filter { it.isNotBlank() }.orEmpty()

                try {
                    if (!e.isMms) {
                        if (m.oldId > 0 && !archiveSmsIds.add(m.oldId)) continue
                        val targets = smsTargets(m).filter { it.isNotBlank() }
                        if (targets.isEmpty()) { notRestored++; continue }
                        for ((i, t) in targets.withIndex()) {
                            val dupKey = RestoreSmsKey(e.date, t.trim(), e.body, e.isMine)
                            val flags = if (i == 0) archived(e)
                                else RestoreMetadataPolicy.Archived(e.locked, 0, "", "")
                            if (smsInventory.take(dupKey, m.flags)) {
                                val exact = singletonNativeSms[dupKey] ?: -1L
                                if (exact > 0 && flags.useful) {
                                    val freshAppRow = repo.db.messages().byTelephonyId(exact, false) == null
                                    track(exact, false, e.isMine, flags, newInsert = false,
                                        lockAllowed = freshAppRow, smsKey = dupKey)
                                }
                                continue
                            }
                            val values = smsValues(t, e, m.flags)
                            if (!flags.useful) {
                                smsBatch.add(PendingSms(dupKey, m.flags, values))
                            } else {
                                // bulkInsert returns a count, not exact IDs. Do not attach
                                // different metadata to otherwise indistinguishable copies.
                                flushSmsBatch()
                                val pending = PendingSms(dupKey, m.flags, values)
                                repo.withRestoreSmsWrite {
                                    requireDefaultSmsRole()
                                    if (cancelled()) throw Cancelled()
                                    if (withoutLateSms(listOf(pending)).isNotEmpty()) {
                                        val id = insertSingleSms(pending)
                                        if (id == null) notRestored++ else {
                                            insertedSms++
                                            track(id, false, e.isMine, flags, newInsert = true,
                                                lockAllowed = true, smsKey = dupKey)
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        if (!seenArchiveMms.add(m.oldId)) continue
                        val slot = MmsRestoreMatcher.Slot(e.date / 1000, e.isMine)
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
                                val matched = candidate?.let { existingMms.takeMatch(slot, it) }
                                if (matched != null) {
                                    val flags = archived(e)
                                    if (matched.unique && matched.fingerprint != null &&
                                        mmsSlots[slot] == 1 && flags.useful) {
                                        val freshAppRow = repo.db.messages().byTelephonyId(matched.id, true) == null
                                        track(matched.id, true, e.isMine, flags,
                                            newInsert = false, lockAllowed = freshAppRow,
                                            expectedFingerprint = matched.fingerprint)
                                    }
                                    continue
                                }
                            }
                        }
                        requireDefaultSmsRole()
                        val sysId = insertSystemMms(context, e, m.flags, convoAddrs, msgParts, stage, own,
                            ::threadIdFor) { fileName ->
                            currentFile = fileName
                            reportWriting(done, total)
                        }
                        currentFile = ""
                        if (sysId != null) {
                            existingMms.recordRestoreInsert(sysId)
                            insertedMms++
                            if (nativeFlags(Uri.withAppendedPath(Telephony.Mms.CONTENT_URI, sysId.toString()))
                                != m.flags) notRestored++
                        } else notRestored++
                        if (sysId != null) track(sysId, true, e.isMine, archived(e),
                            newInsert = true, lockAllowed = true)
                    }
                } catch (e: RestoreRoleLost) {
                    throw e
                } catch (e: RestoreStoreUnavailable) {
                    throw e
                } catch (e: Cancelled) {
                    throw e
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    notRestored++
                }
                if (smsBatch.size >= 100) flushSmsBatch()
            }
            if (stoppedAt >= 0 || cancelled()) throw Cancelled()
            flushSmsBatch()
            requireDefaultSmsRole()
            if (cancelled()) throw Cancelled()
            // The existing merge is not interruptible from the progress UI.
            if (!beginRestoreFinishing(stopNotAllowed, cancelled)) throw Cancelled()
            reportWriting(total, total, force = true)
            tPhase1 = System.currentTimeMillis()
            // Merge the provider into the existing database. Wiping the database also
            // wipes local drafts, marks, unsent messages and schedules, and invalidates IDs.
            progress.report(50, context.getString(com.shomer.messages.R.string.restore_finishing_prep))
            requireDefaultSmsRole()
            // the copy registry must be live BEFORE the re-import scans the
            // system store: on a same-phone restore the old fan-out rows are
            // still there, and without their entries every broadcast copy
            // becomes a duplicate 1:1 message
            if (restoredRegistry.isNotBlank()) {
                com.shomer.messages.util.BroadcastCopies
                    .restoreMerge(context, restoredRegistry)
            }
            var lastStep = 0L
            val importResult = repo.importForRestore(restoreOwner) { phase, n, m ->
                val now = System.currentTimeMillis()
                if (now - lastStep < 400 && n < m) return@importForRestore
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
            applyRestoreFlags(repo, context, flagged)
            val privacyChanged = linkedSetOf<Long>()
            val pendingDrafts = ArrayList<Pair<Long, DraftBackup.Snapshot>>()
            // Notes use their own per-note transaction; a rejected part must
            // not leave a partial note or roll back unrelated archive writes.
            val backupNotesConvo = convos.firstOrNull { NotesChat.isNotes(it.entity) }?.entity
            val phoneNotes = repo.db.conversations().byKey(NotesChat.KEY)
            val noteRestore = NotesChat.putBack(
                context, repo.db, phoneNotes ?: backupNotesConvo?.copy(draft = ""), notesFromBackup
            )
            notRestored += noteRestore.rejected
            val targetNotes = repo.db.conversations().byKey(NotesChat.KEY)
            targetNotes?.let { repo.refreshConversation(it.id) }

            // Resolve conversation ownership before the Room write. Direct inbound
            // admission takes convoMutex then DB; taking it in a Room transaction
            // here would invert that order and deadlock concurrent delivery.
            val scheduledTargets = scheduledLater.mapNotNull { m ->
                val addrs = m.entity.address.split("|").filter { it.isNotBlank() }
                    .ifEmpty { convoById[m.oldConvoId]?.entity?.addresses?.split("|")
                        ?.filter { a -> a.isNotBlank() }.orEmpty() }
                if (addrs.isEmpty() || m.entity.body.isBlank()) {
                    notRestored++
                    null
                } else m to repo.getOrCreateConversation(addrs)
            }
            repo.db.withTransaction {
            for ((m, expected) in scheduledTargets) {
                val convo = repo.db.conversations().byId(expected.id)
                    ?.takeIf { it.convoKey == expected.convoKey && it.addresses == expected.addresses }
                if (convo == null) { notRestored++; continue }
                val existing = repo.db.messages().existsSimilar(
                    convo.id, true, m.entity.body, m.entity.date, m.entity.date)
                if (existing) continue
                // Historical schedules are never live. Preserve the outgoing text in the
                // thread as canceled; sending it later requires an explicit user action.
                if (repo.db.messages().insert(RestoreSchedulePolicy.paused(m.entity, convo.id)) <= 0) {
                    notRestored++
                    continue
                }
                if (m.entity.status == MsgStatus.SCHEDULED || m.entity.scheduledAt != null) pausedSchedules++
                // Retention takes the notification lock before its own Room write.
                repo.refreshConversation(convo.id, allowTrim = false)
            }
            for (c in convos) {
                if (NotesChat.isNotes(c.entity)) {
                    if (c.draft.hasContent) {
                        val target = targetNotes ?: NotesChat.ensure(context, repo.db)
                        pendingDrafts.add(target.id to c.draft)
                    }
                    continue
                }
                val e = c.entity
                val original = e.addressList().map(String::trim).filter(String::isNotEmpty)
                // Drafts are unsent and must keep the archived recipient set.
                // Historical message import may infer an own number; never use
                // those guesses to rewrite a pending draft's recipients.
                val addrs = if (c.draft.hasContent) original else
                    original.filter { PhoneUtils.normalize(it) !in own }.ifEmpty { original }
                if (addrs.isEmpty()) {
                    if (c.draft.hasContent) draftsNotRestored++
                    continue
                }
                val preciseKey = PhoneUtils.convoKey(addrs)
                val wireKey = "wire-mms:$preciseKey"
                val isLegacyAddressKey = e.convoKey == PhoneUtils.legacyConvoKey(addrs)
                val hasStableKey = e.convoKey == preciseKey || e.convoKey == wireKey
                // Changing SIM region can reinterpret a local phone number;
                // a stable key mismatch is not permission to route elsewhere.
                if (c.hasTypedDraft && c.draft.hasContent && !hasStableKey && !isLegacyAddressKey) {
                    draftsNotRestored++
                    continue
                }
                val exact = repo.db.conversations().byKey(e.convoKey)?.takeIf {
                    PhoneUtils.convoKey(it.addressList()) == preciseKey
                }
                val target = exact ?: if (c.draft.hasContent) {
                    val key = if (e.convoKey == wireKey) wireKey else preciseKey
                    val candidate = repo.db.conversations().byKey(key)
                    candidate?.takeIf { PhoneUtils.convoKey(it.addressList()) == preciseKey } ?: run {
                        val fresh = ConversationEntity(convoKey = key, addresses = addrs.joinToString("|"),
                            isGroup = addrs.size > 1, groupMode = e.groupMode)
                        val id = repo.db.conversations().insert(fresh)
                        if (id > 0) fresh.copy(id = id) else null
                    }
                } else repo.findConversationForAddresses(addrs)
                if (target == null) {
                    if (c.draft.hasContent) draftsNotRestored++
                    continue
                }
                if (c.draft.hasContent) pendingDrafts.add(target.id to c.draft)
                val currentPreview = target.draft
                if (e.customName.isNotBlank()) {
                    repo.db.conversations().setCustomName(target.id, e.customName)
                }
                if (e.pinned || e.archived || e.muted || e.notifBlocked || e.hidden ||
                    e.customTone.isNotBlank() || e.vibrateMode != 0 ||
                    e.groupMode != target.groupMode
                ) {
                    repo.db.conversations().applyRestoredSettings(
                        target.id, e.pinned, e.archived, e.muted, e.notifBlocked,
                        e.hidden, currentPreview, e.customTone, e.vibrateMode, e.groupMode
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
            newDraft?.let { pendingDrafts.add(com.shomer.messages.ui.NEW_DRAFT_ID to it) }
            for ((id, draft) in pendingDrafts) {
                when (DraftBackup.install(context, id, draft, draftStage)) {
                    DraftBackup.Install.RESTORED -> {
                        draftsRestored++
                        if (id > 0) repo.refreshDraftPreview(id)
                    }
                    DraftBackup.Install.KEPT_LOCAL -> existingDraftsKept++
                    DraftBackup.Install.FAILED -> draftsNotRestored++
                    DraftBackup.Install.EMPTY -> Unit
                }
            }
            for (id in privacyChanged) {
                com.shomer.messages.notify.NotificationHelper.changeVisibility(context, id) {}
            }


            progress.report(98, finishing)
            runCatching {
                val tEnd = System.currentTimeMillis()
                com.shomer.messages.util.DiagLog.log(context, "backup",
                    "restore timing: write ${(tPhase1 - tStart) / 1000.0}s, " +
                        "rebuild ${(tPhase2 - tPhase1) / 1000.0}s, finish ${(tEnd - tPhase2) / 1000.0}s, " +
                        "msgs=${messages.size} attachedFlags=${flagged.size}")
            }
            ChangeBus.ping()

            // settings saved inside the backup (v3+)
            val settingsResult = settings?.let {
                try {
                    com.shomer.messages.util.SettingsBackup.apply(context, it)
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                  catch (_: Exception) { null }
            }
            // Reclassify restored rows before reporting completion; restoration
            // cannot publish old boolean-only OTP visibility.
            repo.applyChatFilter()
            progress.report(100, null)
            val summary = context.getString(com.shomer.messages.R.string.restore_summary,
                insertedSms + insertedMms + noteRestore.added, notRestored, pausedSchedules)
            val draftSummary = if (draftsRestored + existingDraftsKept + draftsNotRestored > 0) {
                "\n" + context.getString(com.shomer.messages.R.string.restore_drafts_summary,
                    draftsRestored, existingDraftsKept, draftsNotRestored)
            } else ""
            val settingsSummary = when {
                settingsPresent && settingsResult == null ->
                    "\n" + context.getString(com.shomer.messages.R.string.restore_settings_skipped)
                settingsResult != null && settingsResult.protected > 0 ->
                    "\n" + context.getString(com.shomer.messages.R.string.restore_settings_protected)
                else -> ""
            }
            val importSummary = if (importResult.complete) "" else "\n" +
                context.getString(com.shomer.messages.R.string.restore_incomplete_import)
            val complete = RestoreResultPolicy.complete(importResult.complete, notRestored, draftsNotRestored,
                settingsPresent, settingsResult != null)
            val heading = if (complete) "" else
                context.getString(com.shomer.messages.R.string.restore_partial) + "\n"
            Outcome(complete, heading + summary + draftSummary + settingsSummary + importSummary,
                settingsApplied = (settingsResult?.applied ?: 0) > 0)
        } catch (_: RestoreRoleLost) {
            restoreRoleRequired(context)
        } catch (_: RestoreStoreUnavailable) {
            Outcome(false, context.getString(com.shomer.messages.R.string.restore_store_unavailable))
        } catch (_: NativeMmsRestoreIndex.StoreUnavailable) {
            Outcome(false, context.getString(com.shomer.messages.R.string.restore_store_unavailable))
        } catch (_: Cancelled) {
            // Settling the rows already committed is not permission to flush the
            // pending batch or apply any archive settings after the user cancels.
            stopNotAllowed()
            finishCancelledRestore(repo, restoreOwner, context, insertedSms + insertedMms, flagged, progress)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!canRestoreMessages(context)) restoreRoleRequired(context)
            else Outcome(false, reasonFor(context, e, reading = true))
        } catch (e: OutOfMemoryError) {
            Outcome(false, reasonFor(context, e, reading = true))
        } finally {
            if (ownsSyncPause) repo.finishPhoneRestore(restoreOwner)
            tempDir?.let { runCatching { it.deleteRecursively() } }
        }
    }

    private suspend fun finishCancelledRestore(
        repo: Repo, restoreOwner: Any, context: Context, inserted: Int, entries: List<RestoreFlag>, progress: Progress
    ): Outcome {
        var complete = true
        if (inserted > 0 || entries.isNotEmpty()) {
            complete = try {
                if (!canRestoreMessages(context)) false else {
                    val result = repo.importForRestore(restoreOwner)
                    applyRestoreFlags(repo, context, entries)
                    result.complete
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            ChangeBus.ping()
        }
        progress.report(100, null)
        val notice = context.getString(com.shomer.messages.R.string.restore_cancelled_rows, inserted)
        val warning = if (complete) "" else "\n" +
            context.getString(com.shomer.messages.R.string.restore_incomplete_import)
        return Outcome(true, notice + warning, cancelled = true)
    }

    private data class RestoreFlag(
        val id: Long, val isMms: Boolean, val fingerprint: String,
        val source: RestoreMetadataPolicy.Archived, val lockAllowed: Boolean, val newlyInserted: Boolean
    )

    private suspend fun applyRestoreFlags(repo: Repo, context: Context, entries: List<RestoreFlag>) {
        // A provider ID can be reused; direct queries occur outside the app transaction.
        // Require a matching snapshot from both sides of the import before merging metadata.
        for (batch in entries.chunked(200)) {
            val verified = batch.filter { flag ->
                ProviderMessageIdentity.read(context, flag.isMms, flag.id)?.fingerprint == flag.fingerprint
            }
            repo.db.withTransaction {
                for (flag in verified) {
                    val dao = repo.db.messages()
                    val row = dao.byTelephonyId(flag.id, flag.isMms) ?: continue
                    if (row.providerFingerprint != flag.fingerprint) continue
                    val changes = RestoreMetadataPolicy.merge(row, flag.source, flag.lockAllowed, flag.newlyInserted)
                    if (changes.lock) dao.setLocked(row.id, true)
                    changes.status?.let { dao.setStatus(row.id, it) }
                    changes.recipients?.let { dao.setRecipientStatuses(row.id, it) }
                    changes.debug?.let { dao.setDeliveryDebug(row.id, it) }
                }
            }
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
        flags: RestoreReadFlags,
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
            put(Telephony.Mms.READ, if (flags.read) 1 else 0)
            put(Telephony.Mms.SEEN, if (flags.seen) 1 else 0)
            put(Telephony.Mms.MESSAGE_TYPE, if (e.isMine) 128 else 132)
            put(Telephony.Mms.MMS_VERSION, 18)
            put(Telephony.Mms.CONTENT_TYPE, "application/vnd.wap.multipart.related")
            put(Telephony.Mms.MESSAGE_CLASS, "personal")
            put(Telephony.Mms.PRIORITY, 129)
            put(Telephony.Mms.READ_REPORT, 129)
            put(Telephony.Mms.DELIVERY_REPORT, 129)
            put(Telephony.Mms.MESSAGE_ID, "R${java.util.UUID.randomUUID()}")
            put(Telephony.Mms.TRANSACTION_ID, "T${java.util.UUID.randomUUID()}")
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
            if (e.body.isNotBlank() && e.body != placeholder && !MmsStub.isStub(e.body)) {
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


}
