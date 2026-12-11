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
    private const val MAX_SOURCE_BYTES = 48L * 1024 * 1024
    private const val MAX_DRAFT_BYTES = 64L * 1024 * 1024
    private const val RESERVED_FREE_BYTES = 8L * 1024 * 1024

    fun ownedPart(context: Context, path: String): File? = runCatching {
        val parts = File(context.filesDir, "parts").canonicalFile
        val file = File(path).canonicalFile
        file.takeIf { it.path.startsWith(parts.path + File.separator) && it.isFile }
    }.getOrNull()

    suspend fun stage(context: Context, uri: Uri, current: List<Triple<String, String, String>>, external: Boolean = false):
        Triple<String, String, String>? {
        if (uri.scheme != "content" || (external && uri.authority?.startsWith(context.packageName) == true) ||
            current.size >= AttachLimits.MAX_ITEMS) return null
        // WithContext checks cancellation when switching back to main too, so keep
        // the temporary path outside this block and delete it on either failure path.
        var staging: File? = null
        return try {
            val result = withContext(Dispatchers.IO) {
                val resolver = context.contentResolver
                val mime = resolver.getType(uri)?.lowercase(java.util.Locale.ROOT)
                    ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                        uri.lastPathSegment.orEmpty().substringAfterLast('.', "").lowercase(java.util.Locale.ROOT))
                    ?: return@withContext null
                if (!(mime.startsWith("image/") || mime.startsWith("video/") ||
                        mime.startsWith("audio/") || mime in setOf("text/vcard", "text/x-vcard"))) return@withContext null
                val dir = File(context.filesDir, "parts").apply { mkdirs() }
                val stagedSize = current.sumOf { File(it.first).length() }.coerceAtLeast(0)
                val available = minOf(MAX_SOURCE_BYTES, MAX_DRAFT_BYTES - stagedSize, dir.usableSpace - RESERVED_FREE_BYTES)
                if (available <= 0 || !AttachLimits.fits(context, current, mime, 0)) return@withContext null
                val limit = if (mime.startsWith("video/") || (mime.startsWith("image/") && mime != "image/gif")) {
                    // Photos and videos can be compressed after staging.
                    available
                } else {
                    // Other media is sent as-is. Bound its source read at the
                    // exact same carrier ceiling used to accept the finished file.
                    var fits = 0L
                    var tooLarge = available + 1
                    while (tooLarge - fits > 1) {
                        val mid = fits + (tooLarge - fits) / 2
                        if (AttachLimits.fits(context, current, mime, mid)) fits = mid else tooLarge = mid
                    }
                    fits
                }
                if (limit <= 0) return@withContext null
                val ext = MimeExt.forMime(mime)
                val display = runCatching {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null }
                }.getOrNull()
                val name = display?.substringBeforeLast('.')?.replace(Regex("[^A-Za-z0-9 _-]"), "")
                    ?.trim()?.take(40)?.takeIf(String::isNotBlank)
                val out = File.createTempFile("attachment_", ext, dir)
                staging = out
                val job = currentCoroutineContext()
                val size = resolver.openInputStream(uri)?.use { input ->
                    out.outputStream().use { copyWithinLimit(input, it, limit) { job.ensureActive() } }
                } ?: 0
                if (size <= 0 || !AttachLimits.fits(context, current, mime, size)) return@withContext null
                Triple(out.absolutePath, mime, (name?.plus(ext) ?: out.name))
            }
            if (result == null) staging?.delete()
            result
        } catch (e: CancellationException) {
            staging?.delete()
            throw e
        } catch (_: Exception) {
            staging?.delete()
            null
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
