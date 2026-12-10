package com.shomer.messages.ui

import android.app.Activity
import android.net.Uri
import android.os.Environment
import androidx.appcompat.app.AlertDialog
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
        activity: Activity,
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
        activity: Activity, root: File, dir: File,
        suffixes: List<String>, onPick: (Uri, String) -> Unit,
        confined: Boolean
    ) {
        if (activity.isFinishing) return
        if (confined && !inside(root, dir)) return
        val listed = try { dir.listFiles() } catch (_: Exception) { null }
        val label = labelFor(activity, root, dir)
        val parent = dir.parentFile
        val canGoUp = if (confined) {
            parent != null && inside(root, parent)
        } else dir.absolutePath != root.absolutePath && parent != null

        val entries = ArrayList<Pair<String, () -> Unit>>()
        if (canGoUp) entries.add(activity.getString(R.string.browse_up) to {
            open(activity, root, parent!!, suffixes, onPick, confined)
        })
        if (listed != null) {
            listed.filter { it.isDirectory && !it.name.startsWith(".") && (!confined || inside(root, it)) }
                .sortedBy { it.name.lowercase() }
                .forEach { d -> entries.add("${d.name}/" to { open(activity, root, d, suffixes, onPick, confined) }) }
            listed.filter { f ->
                f.isFile && (!confined || inside(root, f)) &&
                    suffixes.any { f.name.endsWith(it, ignoreCase = true) }
            }
                .sortedByDescending { it.name }
                .forEach { f -> entries.add(f.name to { onPick(Uri.fromFile(f), f.name) }) }
        }

        val b = DsmsAlertBuilder(activity)
            .setTitle(label)
            .setNegativeButton(android.R.string.cancel, null)
        val nothing = listed == null ||
            entries.size == (if (canGoUp) 1 else 0)
        if (nothing) {
            val msg = if (listed == null) activity.getString(R.string.browse_cant_open, label)
                else activity.getString(R.string.browse_empty, label)
            if (canGoUp) {
                b.setMessage(msg)
                b.setPositiveButton(R.string.browse_up) { _, _ ->
                    open(activity, root, parent!!, suffixes, onPick, confined)
                }
            } else b.setMessage(msg)
        } else {
            b.setItems(entries.map { it.first }.toTypedArray()) { _, which -> entries[which].second() }
        }
        b.show()
    }

    private fun inside(root: File, entry: File): Boolean = try {
        val r = root.canonicalPath
        val path = entry.canonicalPath
        path == r || path.startsWith(r.trimEnd(File.separatorChar) + File.separator)
    } catch (_: Exception) {
        false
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
