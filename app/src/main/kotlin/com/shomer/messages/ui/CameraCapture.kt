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
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** One outstanding camera launch, owned by this particular Activity's saved state. */
internal class CameraCapture {
    companion object {
        const val REQ = 241
        private const val NAME = "camera_capture_name"
        private const val OWNER = "camera_capture_owner"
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
                    start(activity, video = which == 1, owner = target)
                }
            }
        }.create()
        Dialogs.narrowToLabels(picked, labels)
        picked.show()
    }

    private fun start(activity: Activity, video: Boolean, owner: String) {
        var output: File? = null
        try {
            val dir = staging(activity).apply { mkdirs() }
            pruneAbandoned(activity, dir)
            val file = File.createTempFile("capture_", if (video) ".mp4" else ".jpg", dir)
            output = file
            val capture = requireNotNull(CameraPending.validate(file.name, owner))
            val uri = uri(activity, file)
            val intent = Intent(if (video) MediaStore.ACTION_VIDEO_CAPTURE else MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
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
        val mime = if (captured.video) "video/mp4" else "image/jpeg"
        val size = from.length()
        if (size > 0) {
            if (current().size < AttachLimits.MAX_ITEMS && AttachLimits.fits(activity, current(), mime, size)) {
                val named = runCatching {
                    val dest = File.createTempFile("attachment_", if (captured.video) ".mp4" else ".jpg", from.parentFile!!.parentFile)
                    if (from.renameTo(dest)) dest else { dest.delete(); null }
                }.getOrNull()
                if (named != null) {
                    add(named.absolutePath, mime, if (captured.video) "Video.mp4" else "Photo.jpg")
                    return null
                }
                from.delete()
                notice(activity, activity.getString(R.string.camera_failed))
            } else {
                from.delete()
                notice(activity, activity.getString(if (captured.video) R.string.camera_one_video else R.string.camera_too_big))
            }
            return null
        }

        from.delete()
        val returned = data?.data?.takeIf { it.scheme == "content" && it.authority?.startsWith(activity.packageName) != true }
        if (returned == null) { notice(activity, activity.getString(R.string.camera_failed)); return null }
        importing = true
        return activity.lifecycleScope.launch {
            try {
                prior?.join()
                if (activity.isFinishing || owner() != captured.owner) return@launch
                val part = ComposeAttachments.stage(activity, returned, current(), external = true)
                if (part == null) { notice(activity, activity.getString(R.string.camera_failed)); return@launch }
                if (!activity.isFinishing && owner() == captured.owner &&
                    current().size < AttachLimits.MAX_ITEMS &&
                    part.second.startsWith(if (captured.video) "video/" else "image/") &&
                    AttachLimits.fits(activity, current(), part.second, File(part.first).length())) {
                    add(part.first, part.second, part.third)
                } else ComposeAttachments.ownedPart(activity, part.first)?.delete()
            } finally { importing = false }
        }
    }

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
