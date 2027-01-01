package com.shomer.messages.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.shomer.messages.util.AttachLimits
import com.shomer.messages.util.MimeExt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

internal object ComposeAttachments {
    fun ownedPart(context: Context, path: String): File? = runCatching {
        val parts = File(context.filesDir, "parts").canonicalFile
        val file = File(path).canonicalFile
        file.takeIf { it.path.startsWith(parts.path + File.separator) && it.isFile }
    }.getOrNull()

    enum class Failure { UNREADABLE, UNSUPPORTED, LIMIT }
    data class Staged(val item: Triple<String, String, String>? = null, val failure: Failure? = null)
    suspend fun stage(context: Context, uri: Uri, current: List<Triple<String, String, String>>,
                      external: Boolean = false, localPicker: Boolean = false): Staged {
        if (current.size >= AttachLimits.MAX_ITEMS) return Staged(failure = Failure.LIMIT)
        // A raw path may only come from our own explicit in-app file browser.
        // Never accept file:// from a foreign intent or picker result.
        val local = if (localPicker && !external && uri.scheme == "file") runCatching {
            @Suppress("DEPRECATION")
            val root = android.os.Environment.getExternalStorageDirectory().canonicalFile
            val file = File(uri.path ?: return Staged(failure = Failure.UNREADABLE)).canonicalFile
            file.takeIf { it.path.startsWith(root.path + File.separator) && it.isFile && it.canRead() }
        }.getOrNull() else null
        if (local == null && (uri.scheme != "content" ||
                (external && uri.authority?.startsWith(context.packageName) == true)))
            return Staged(failure = Failure.UNREADABLE)
        // WithContext checks cancellation when switching back to main too, so keep
        // the temporary path outside this block and delete it on either failure path.
        var staging: File? = null
        return try {
            val result = withContext(Dispatchers.IO) {
                val resolver = context.contentResolver
                val display = local?.name ?: runCatching {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null }
                }.getOrNull() ?: uri.lastPathSegment
                val suffix = DocumentAttachmentPolicy.extensionOf(display)
                val map = android.webkit.MimeTypeMap.getSingleton()
                val inferred = suffix?.let(map::getMimeTypeFromExtension)
                val declared = if (local != null) null else resolver.getType(uri)
                val mime = DocumentAttachmentPolicy.transport(declared, inferred)
                    ?: return@withContext Staged(failure = Failure.UNSUPPORTED)
                val dir = File(context.filesDir, "parts").apply { mkdirs() }
                val stagedSize = current.sumOf { File(it.first).length() }.coerceAtLeast(0)
                val available = AttachmentStagingBudget.available(stagedSize, dir.usableSpace)
                if (available <= 0 || !AttachLimits.fits(context, current, mime, 0)) return@withContext Staged(failure = Failure.LIMIT)
                val limit = if (mime.startsWith("video/") || (mime.startsWith("image/") && mime != "image/gif")) {
                    // Photos and videos can be compressed after staging.
                    available
                } else {
                    // Other media is sent as-is. Bound its source read at the
                    // exact same carrier ceiling used to accept the finished file.
                    minOf(available, AttachLimits.fixedAllowance(context, current))
                }
                if (limit <= 0) return@withContext Staged(failure = Failure.LIMIT)
                val mapped = MimeExt.forMime(mime)
                val ext = if (mime == DocumentAttachmentPolicy.BINARY || mapped == ".bin")
                    suffix?.let { ".$it" } ?: mapped else mapped
                val name = DocumentAttachmentPolicy.label(display, ext, current.map { it.third })
                val out = File.createTempFile("attachment_", ext, dir)
                staging = out
                val job = currentCoroutineContext()
                val size = (local?.inputStream() ?: resolver.openInputStream(uri))?.use { input ->
                    out.outputStream().use { copyWithinLimit(input, it, limit) { job.ensureActive() } }
                } ?: 0
                if (size <= 0) return@withContext Staged(failure = Failure.UNREADABLE)
                if (!AttachLimits.fits(context, current, mime, size)) return@withContext Staged(failure = Failure.LIMIT)
                Staged(item = Triple(out.absolutePath, mime, name))
            }
            if (result.item == null) staging?.delete()
            result
        } catch (e: CancellationException) {
            staging?.delete()
            throw e
        } catch (_: AttachmentLimitExceeded) {
            staging?.delete()
            Staged(failure = Failure.LIMIT)
        } catch (_: Exception) {
            staging?.delete()
            Staged(failure = Failure.UNREADABLE)
        }
    }
}

internal fun showDraftAttachmentActions(
    activity: android.app.Activity,
    item: Triple<String, String, String>,
    remove: () -> Unit
) {
    val file = ComposeAttachments.ownedPart(activity, item.first) ?: run { remove(); return }
    if (item.second.startsWith("audio/")) {
        DsmsAlertBuilder(activity)
            .setTitle(item.third)
            .setItems(arrayOf(activity.getString(com.shomer.messages.R.string.play), activity.getString(com.shomer.messages.R.string.remove))) { _, selected ->
                if (selected == 0) AudioPlayerDialog.show(activity, file.absolutePath, item.third, onOpenExternal = {
                    runCatching {
                        val uri = androidx.core.content.FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
                        activity.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW)
                            .setDataAndType(uri, item.second)
                            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    }
                }) else remove()
            }.show()
    } else {
        DsmsAlertBuilder(activity)
            .setMessage(activity.getString(com.shomer.messages.R.string.remove_one_confirm, item.third))
            .setPositiveButton(com.shomer.messages.R.string.remove) { _, _ -> remove() }
            .setNegativeButton(android.R.string.cancel, null).show()
    }
}

/** Report the actual failure categories instead of calling every rejected file too big. */
internal class AttachmentFailures(private var limited: Int = 0) {
    private var unreadable = 0
    private var unsupported = 0
    fun add(reason: ComposeAttachments.Failure?) {
        when (reason) {
            ComposeAttachments.Failure.LIMIT -> limited++
            ComposeAttachments.Failure.UNSUPPORTED -> unsupported++
            else -> unreadable++
        }
    }
    fun show(context: Context) {
        val messages = ArrayList<String>(3)
        if (limited > 0) messages.add(context.getString(com.shomer.messages.R.string.attach_skipped, limited))
        if (unreadable > 0) messages.add(context.getString(com.shomer.messages.R.string.attach_unreadable_count, unreadable))
        if (unsupported > 0) messages.add(context.getString(com.shomer.messages.R.string.attach_unsupported_count, unsupported))
        if (messages.isNotEmpty()) DsmsToast.makeText(context, messages.joinToString("\n"),
            android.widget.Toast.LENGTH_LONG).show()
    }
}
