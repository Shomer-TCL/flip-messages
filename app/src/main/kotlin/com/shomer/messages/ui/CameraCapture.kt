package com.shomer.messages.ui

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.shomer.messages.R
import com.shomer.messages.util.AttachLimits
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

/** One outstanding camera launch, owned by this particular Activity's saved state. */
internal class CameraCapture {
    companion object {
        const val REQ = 241
        private const val NAME = "camera_capture_name"
        private const val OWNER = "camera_capture_owner"
        private const val VIDEO_DURATION_SECONDS = 300
        private const val GRANTS = Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION
        private fun staging(activity: Activity) = File(activity.filesDir, "parts/camera-pending")
    }

    private var pending: CameraPending? = null
    private var importing = false

    fun save(state: Bundle) {
        pending?.let {
            state.putString(NAME, it.name)
            state.putString(OWNER, it.owner)
        }
    }

    fun restore(state: Bundle?) {
        pending = state?.getString(NAME)?.let { CameraPending.validate(it, state.getString(OWNER).orEmpty()) }
    }

    fun abandon(activity: Activity) {
        val captured = pending ?: return
        pending = null
        ownedFile(activity, captured)?.let { discard(activity, it) }
    }

    fun choose(activity: ComponentActivity, current: () -> List<Triple<String, String, String>>,
               owner: () -> String?) {
        if (pending != null || importing || owner() == null) return
        if (current().size >= AttachLimits.MAX_ITEMS) {
            notice(activity, activity.getString(R.string.camera_full, AttachLimits.MAX_ITEMS))
            return
        }
        val labels = arrayOf(activity.getString(R.string.attach_menu_photo), activity.getString(R.string.attach_menu_video))
        val picked = Dialogs.centeredItems(
            DsmsAlertBuilder(activity)
                .setCustomTitle(Dialogs.title(activity, activity.getString(R.string.attach_menu_camera))),
            labels
        ) { which ->
            val target = owner()
            if (pending == null && !importing && target != null) {
                if (which == 1 && current().any { it.second.startsWith("video/") }) {
                    notice(activity, activity.getString(R.string.camera_one_video))
                } else if (current().size < AttachLimits.MAX_ITEMS) {
                    start(activity, video = which == 1, owner = target, current = current())
                }
            }
        }.create()
        Dialogs.narrowToLabels(picked, labels)
        picked.show()
    }

    private fun start(activity: Activity, video: Boolean, owner: String, current: List<Triple<String, String, String>>) {
        var output: File? = null
        try {
            val dir = staging(activity).apply { mkdirs() }
            pruneAbandoned(activity, dir)
            val room = AttachmentStagingBudget.available(stagedBytes(current), dir.usableSpace)
            if (room == 0L) {
                notice(activity, activity.getString(R.string.camera_storage_limit))
                return
            }
            val file = File.createTempFile("capture_", if (video) ".mp4" else ".jpg", dir)
            output = file
            val capture = requireNotNull(CameraPending.validate(file.name, owner))
            val uri = uri(activity, file)
            val intent = Intent(if (video) MediaStore.ACTION_VIDEO_CAPTURE else MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                // Limits are requests to an external activity; enforce the byte
                // budget ourselves before adopting its returned data.
                putExtra(MediaStore.EXTRA_SIZE_LIMIT, room)
                if (video) putExtra(MediaStore.EXTRA_DURATION_LIMIT, VIDEO_DURATION_SECONDS)
                clipData = ClipData.newRawUri("output", uri)
                addFlags(GRANTS)
            }
            pending = capture
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, REQ)
        } catch (_: Exception) {
            pending = null
            output?.let { discard(activity, it) }
            notice(activity, activity.getString(R.string.camera_none))
        }
    }

    fun onResult(activity: ComponentActivity, resultCode: Int, data: Intent?,
                 current: () -> List<Triple<String, String, String>>, owner: () -> String?, prior: Job?,
                 add: (String, String, String) -> Unit): Job? {
        val captured = pending ?: return null // never fall back to an unrelated path or returned URI
        pending = null
        // The source is our exact grant. A missing/unexpected path cannot identify a launch.
        val from = ownedFile(activity, captured) ?: return null
        revoke(activity, from)
        if (owner() != captured.owner || activity.isFinishing) { from.delete(); return null }
        if (resultCode != Activity.RESULT_OK) {
            from.delete()
            notice(activity, activity.getString(R.string.camera_cancelled))
            return null
        }
        importing = true
        return activity.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var dest: File? = null
            var adopted = false
            try {
                prior?.join()
                if (activity.isFinishing || owner() != captured.owner) return@launch
                val mime = if (captured.video) "video/mp4" else "image/jpeg"
                val size = from.length()
                val part = if (size > 0L) {
                    val attachments = current().toList()
                    if (!AttachLimits.fits(activity, attachments, mime, size)) {
                        notice(activity, activity.getString(
                            if (captured.video) R.string.camera_one_video else R.string.camera_too_big))
                        return@launch
                    }
                    val copied = withContext(Dispatchers.IO) {
                        val dir = from.parentFile!!.parentFile!!
                        val staged = stagedBytes(attachments)
                        val free = dir.usableSpace
                        if (!AttachmentStagingBudget.acceptsOutput(size, staged, free)) return@withContext null
                        val limit = AttachmentStagingBudget.available(staged, free)
                        // Copy to a distinct inode: revoking an Intent grant cannot
                        // close a file descriptor the external camera left open.
                        val file = File.createTempFile("attachment_", if (captured.video) ".mp4" else ".jpg", dir)
                        dest = file
                        val work = currentCoroutineContext()
                        val count = from.inputStream().use { input ->
                            file.outputStream().use { output -> copyWithinLimit(input, output, limit) { work.ensureActive() } }
                        }
                        if (count <= 0L) return@withContext null
                        Triple(file.absolutePath, mime, if (captured.video) "Video.mp4" else "Photo.jpg")
                    }
                    if (copied == null) {
                        notice(activity, activity.getString(R.string.camera_storage_limit))
                        return@launch
                    }
                    copied
                } else {
                    // Some cameras return a URI instead of using the target grant.
                    // This still goes through the normal byte-bounded staging path.
                    val returned = data?.data?.takeIf {
                        it.scheme == "content" && it.authority?.startsWith(activity.packageName) != true
                    }
                    if (returned == null) {
                        notice(activity, activity.getString(R.string.camera_failed))
                        return@launch
                    }
                    ComposeAttachments.stage(activity, returned, current(), external = true).item
                        ?.also { dest = ComposeAttachments.ownedPart(activity, it.first) }
                        ?: run {
                            notice(activity, activity.getString(R.string.camera_storage_limit))
                            return@launch
                        }
                }
                if (!activity.isFinishing && owner() == captured.owner &&
                    part.second.startsWith(if (captured.video) "video/" else "image/") &&
                    AttachLimits.fits(activity, current(), part.second, File(part.first).length())) {
                    add(part.first, part.second, part.third)
                    adopted = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice(activity, activity.getString(R.string.camera_failed))
            } finally {
                from.delete()
                if (!adopted) dest?.delete()
                importing = false
            }
        }
    }

    private fun stagedBytes(attachments: List<Triple<String, String, String>>): Long =
        attachments.sumOf { File(it.first).length() }.coerceAtLeast(0L)

    private fun pruneAbandoned(activity: Activity, directory: File) {
        // Accepted captures were moved out before they reached a draft; only
        // the old staging grants are considered here.
        val now = System.currentTimeMillis()
        runCatching {
            directory.listFiles().orEmpty().asSequence().mapNotNull { f ->
                if (!CameraPending.expired(f.lastModified(), now)) null
                else CameraPending.validate(f.name, "expired")?.let { ownedFile(activity, it) }
            }.take(24).forEach { discard(activity, it) }
        }
    }

    private fun ownedFile(activity: Activity, capture: CameraPending): File? = runCatching {
        val dir = staging(activity).canonicalFile
        val file = File(dir, capture.name)
        file.takeIf { it.canonicalFile == it && it.isFile }
    }.getOrNull()

    private fun uri(activity: Activity, file: File) =
        FileProvider.getUriForFile(activity, activity.packageName + ".fileprovider", file)

    private fun revoke(activity: Activity, file: File) {
        runCatching { activity.revokeUriPermission(uri(activity, file), GRANTS) }
    }

    private fun discard(activity: Activity, file: File) {
        revoke(activity, file)
        runCatching { file.delete() }
    }

    private fun notice(activity: Activity, text: String) {
        if (activity.isFinishing) return
        runCatching {
            DsmsAlertBuilder(activity)
                .setCustomTitle(Dialogs.title(activity, activity.getString(R.string.attach_menu_camera)))
                .setMessage(text)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }
}
