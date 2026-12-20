package com.shomer.messages.ui

import android.app.Activity
import android.net.Uri
import android.os.Environment
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.shomer.messages.R
import java.io.File

/**
 * A tiny D-pad file browser, used when the phone has no system file picker.
 * A plain list popup: "Up a folder", then folders, then matching files.
 * Starts in Download. Restore can confine browsing to a selected folder.
 * Picking a file calls [onPick] with a file:// Uri and the file name.
 */
object FileBrowserDialog {

    fun show(
        activity: ComponentActivity,
        suffixes: List<String>,
        onPick: (Uri, String) -> Unit,
        start: File? = null,
        boundary: File? = null
    ) {
        @Suppress("DEPRECATION")
        val root = boundary ?: Environment.getExternalStorageDirectory()
        @Suppress("DEPRECATION")
        val dir = start ?: Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        open(activity, root, dir, suffixes, onPick, confined = boundary != null)
    }

    private fun open(
        activity: ComponentActivity, root: File, dir: File,
        suffixes: List<String>, onPick: (Uri, String) -> Unit,
        confined: Boolean
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val label = labelFor(activity, root, dir)
        val loading = DsmsAlertBuilder(activity)
            .setTitle(label)
            .setMessage(R.string.browse_loading)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        val observer = object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) { loading.dismiss() }
        }
        activity.lifecycle.addObserver(observer)
        val readJob = activity.lifecycleScope.launch {
            val listing = withContext(Dispatchers.IO) {
                val operation = currentCoroutineContext()
                listLocalFolder(root, dir, suffixes, confined) { operation.ensureActive() }
            }
            ensureActive()
            // Cancel/Back dismisses this exact owner and must not pop another
            // dialog after I/O returns, even if that I/O couldn't be interrupted.
            if (!loading.isShowing || activity.isFinishing || activity.isDestroyed ||
                !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
            loading.setOnDismissListener(null)
            activity.lifecycle.removeObserver(observer)
            loading.dismiss()
            showListing(activity, root, listing, suffixes, onPick, confined, label)
        }
        loading.setOnDismissListener {
            activity.lifecycle.removeObserver(observer)
            readJob.cancel()
        }
    }

    private fun showListing(
        activity: ComponentActivity, root: File, listing: LocalFolderListing,
        suffixes: List<String>, onPick: (Uri, String) -> Unit,
        confined: Boolean, label: String
    ) {
        val parent = listing.parent
        val entries = ArrayList<Pair<String, () -> Unit>>()
        if (parent != null) entries.add(activity.getString(R.string.browse_up) to {
            open(activity, root, parent, suffixes, onPick, confined)
        })
        listing.directories.forEach { folder ->
            entries.add("${folder.name}/" to { open(activity, root, folder, suffixes, onPick, confined) })
        }
        listing.files.forEach { file ->
            entries.add(file.name to { onPick(Uri.fromFile(file), file.name) })
        }
        val builder = DsmsAlertBuilder(activity)
            .setTitle(label)
            .setNegativeButton(android.R.string.cancel, null)
        if (!listing.readable || (listing.directories.isEmpty() && listing.files.isEmpty())) {
            builder.setMessage(activity.getString(
                if (listing.readable) R.string.browse_empty else R.string.browse_cant_open, label))
            if (parent != null) builder.setPositiveButton(R.string.browse_up) { _, _ ->
                open(activity, root, parent, suffixes, onPick, confined)
            }
        } else {
            builder.setItems(entries.map { it.first }.toTypedArray()) { _, which -> entries[which].second() }
        }
        builder.show()
    }

    private fun labelFor(activity: Activity, root: File, dir: File): String {
        val r = root.absolutePath
        val d = dir.absolutePath
        return when {
            d == r -> activity.getString(R.string.browse_phone_storage)
            d.startsWith("$r/") -> d.removePrefix("$r/")
            else -> d
        }
    }
}
