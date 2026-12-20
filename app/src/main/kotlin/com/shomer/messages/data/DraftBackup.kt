package com.shomer.messages.data

import android.content.Context
import android.util.JsonReader
import android.util.JsonWriter
import com.shomer.messages.ui.ComposeAttachments
import com.shomer.messages.ui.DraftPrompt
import com.shomer.messages.util.AttachLimits
import com.shomer.messages.util.MimeExt
import com.shomer.messages.util.Prefs
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipException

/**
 * A composer snapshot, not the Room inbox preview. File paths never appear in
 * its JSON: only random archive keys enter the zip, and restore creates new
 * files within the app's parts directory.
 */
internal object DraftBackup {
    const val ENTRY_PREFIX = "draft-parts/"
    const val MAX_FILE_BYTES = 48L * 1024 * 1024
    private const val MAX_DRAFT_BYTES = 64L * 1024 * 1024
    private const val RESERVE = 16L * 1024 * 1024
    private val entryPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    data class Attachment(val entry: String, val mime: String, val name: String, val size: Long)
    data class Snapshot(
        val text: String = "",
        val start: Int = text.length,
        val end: Int = text.length,
        val attachments: List<Attachment> = emptyList(),
        val recipients: String? = null,
        val query: String = "",
        val groupMode: Int? = null
    ) {
        val hasContent get() = text.isNotEmpty() || attachments.isNotEmpty() ||
            !recipients.isNullOrEmpty() || query.isNotEmpty()
    }

    data class Export(val draft: Snapshot, val sources: List<File>)
    enum class Install { EMPTY, RESTORED, KEPT_LOCAL, FAILED }

    class Incomplete : java.io.IOException()

    fun validKey(key: String) = entryPattern.matches(key)

    fun capture(context: Context, stored: Prefs.StoredDraft): Export {
        val pairs = DraftPrompt.references(stored.attachments).map { (path, mime, name) ->
            val file = ComposeAttachments.ownedPart(context, path) ?: throw Incomplete()
            val size = file.length()
            if (size <= 0L) throw Incomplete()
            Attachment(UUID.randomUUID().toString(), mime, name, size) to file
        }
        val snapshot = Snapshot(stored.text, stored.start, stored.end, pairs.map { it.first },
            stored.recipients, stored.recipientQuery, stored.groupMode)
        validate(snapshot)
        return Export(snapshot, pairs.map { it.second })
    }

    fun write(w: JsonWriter, draft: Snapshot) {
        w.beginObject()
        w.name("text").value(draft.text)
        w.name("selectionStart").value(draft.start.toLong())
        w.name("selectionEnd").value(draft.end.toLong())
        draft.recipients?.let { w.name("recipients").value(it) }
        if (draft.query.isNotEmpty()) w.name("recipientQuery").value(draft.query)
        draft.groupMode?.let { w.name("groupMode").value(it.toLong()) }
        w.name("attachments").beginArray()
        for (part in draft.attachments) {
            w.beginObject()
            w.name("entry").value(part.entry)
            w.name("mime").value(part.mime)
            w.name("name").value(part.name)
            w.name("size").value(part.size)
            w.endObject()
        }
        w.endArray()
        w.endObject()
    }

    fun read(r: JsonReader, budget: RestoreBudget): Snapshot {
        budget.record()
        var text = ""
        var start: Int? = null
        var end: Int? = null
        var recipients: String? = null
        var query = ""
        var groupMode: Int? = null
        val parts = ArrayList<Attachment>()
        r.beginObject()
        while (r.hasNext()) when (r.nextName()) {
            "text" -> text = r.nextString()
            "selectionStart" -> start = r.nextInt()
            "selectionEnd" -> end = r.nextInt()
            "recipients" -> recipients = r.nextString()
            "recipientQuery" -> query = r.nextString()
            "groupMode" -> groupMode = r.nextInt()
            "attachments" -> {
                r.beginArray()
                while (r.hasNext()) {
                    budget.record()
                    if (parts.size >= AttachLimits.MAX_ITEMS) throw RestoreTooLarge()
                    var key = ""; var mime = ""; var name = ""; var size = 0L
                    r.beginObject()
                    while (r.hasNext()) when (r.nextName()) {
                        "entry" -> key = r.nextString()
                        "mime" -> mime = r.nextString()
                        "name" -> name = r.nextString()
                        "size" -> size = r.nextLong()
                        else -> r.skipValue()
                    }
                    r.endObject()
                    parts.add(Attachment(key, mime, name, size))
                }
                r.endArray()
            }
            else -> r.skipValue()
        }
        r.endObject()
        return Snapshot(text, (start ?: text.length).coerceIn(0, text.length),
            (end ?: start ?: text.length).coerceIn(0, text.length), parts, recipients,
            query, groupMode?.takeIf { it == GroupMode.BROADCAST || it == GroupMode.GROUP_MMS }).also(::validate)
    }

    private fun validate(draft: Snapshot) {
        if (draft.attachments.size > AttachLimits.MAX_ITEMS || draft.attachments.any { it.size > MAX_FILE_BYTES } ||
            draft.attachments.sumOf { it.size.coerceIn(0L, MAX_FILE_BYTES) } > MAX_DRAFT_BYTES) throw RestoreTooLarge()
        val keys = HashSet<String>()
        if (draft.attachments.any {
            !validKey(it.entry) || !keys.add(it.entry) || it.size <= 0 ||
                it.mime.isBlank() || it.mime.length > 128 || it.name.length > 512 ||
                (it.mime + it.name).any { ch -> ch == '\u0001' || ch == '\r' || ch == '\n' || ch == '\u0000' }
        }) throw ZipException("invalid draft attachment metadata")
    }

    fun stagedFilesPresent(draft: Snapshot, stage: File): Boolean =
        draft.attachments.all { part ->
            val file = File(stage, part.entry)
            file.isFile && file.length() == part.size
        }

    fun writeFile(source: File, out: OutputStream, expectedBytes: Long) {
        source.inputStream().use { copyExact(it, out, expectedBytes) }
    }

    private fun copyExact(input: InputStream, out: OutputStream, expectedBytes: Long) {
        val block = ByteArray(8192)
        var remaining = expectedBytes
        while (remaining > 0) {
            val n = input.read(block, 0, minOf(block.size.toLong(), remaining).toInt())
            if (n <= 0) throw Incomplete()
            out.write(block, 0, n)
            remaining -= n
        }
        if (input.read() != -1) throw Incomplete()
    }

    fun install(context: Context, target: Long, draft: Snapshot, stage: File): Install {
        if (!draft.hasContent) return Install.EMPTY
        val prefs = Prefs.get(context)
        if (prefs.storedDraft(target).hasContent) return Install.KEPT_LOCAL
        val files = ArrayList<File>()
        var installed = false
        return try {
            val parts = File(context.filesDir, "parts")
            if (draft.attachments.isNotEmpty() && ((!parts.isDirectory && !parts.mkdirs()) ||
                    parts.usableSpace < draft.attachments.sumOf { it.size } + RESERVE)) return Install.FAILED
            val moved = draft.attachments.map { part ->
                // The suffix comes from the MIME extension lookup, never the supplied display name.
                val ext = MimeExt.forMime(part.mime).takeIf { it.matches(Regex("\\.[a-zA-Z0-9]{1,10}")) } ?: ".bin"
                val dest = File.createTempFile("draft_restore_", ext, parts)
                files.add(dest)
                dest.outputStream().use { writeFile(File(stage, part.entry), it, part.size) }
                Triple(dest.absolutePath, part.mime, part.name)
            }
            when (prefs.installDraftResult(target, draft.text, DraftPrompt.encode(moved),
                draft.start, draft.end, draft.recipients, draft.query, draft.groupMode, durable = true)) {
                Prefs.DraftInstall.INSTALLED -> { installed = true; Install.RESTORED }
                Prefs.DraftInstall.KEPT_LOCAL -> Install.KEPT_LOCAL
                Prefs.DraftInstall.WRITE_FAILED -> Install.FAILED
            }
        } catch (_: java.io.IOException) {
            Install.FAILED
        } catch (_: SecurityException) {
            Install.FAILED
        } finally {
            if (!installed) files.forEach { it.delete() }
        }
    }
}
