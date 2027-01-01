package com.shomer.messages.ui

import java.io.File
import java.io.IOException

internal data class LocalFolderListing(
    val parent: File?,
    val directories: List<File>,
    val files: List<File>,
    val readable: Boolean
)

internal fun listLocalFolder(
    root: File, dir: File, suffixes: List<String>, confined: Boolean,
    checkActive: () -> Unit = {}
): LocalFolderListing {
    checkActive()
    val canonicalRoot = if (confined) canonicalFile(root) else null
    fun allowed(entry: File): Boolean {
        if (!confined) return true
        val base = canonicalRoot ?: return false
        val candidate = canonicalFile(entry) ?: return false
        return candidate == base ||
            candidate.path.startsWith(base.path.trimEnd(File.separatorChar) + File.separator)
    }
    if (!allowed(dir)) return LocalFolderListing(null, emptyList(), emptyList(), false)
    val parent = dir.parentFile?.takeIf {
        if (confined) allowed(it) else dir.absolutePath != root.absolutePath
    }
    val entries = try { dir.listFiles() } catch (_: SecurityException) { null }
        ?: return LocalFolderListing(parent, emptyList(), emptyList(), false)
    val directories = ArrayList<File>()
    val files = ArrayList<File>()
    for (entry in entries) {
        checkActive()
        if (entry.isDirectory && !entry.name.startsWith(".") && allowed(entry)) directories.add(entry)
        else if (entry.isFile && !entry.name.startsWith(".") &&
            (suffixes.isEmpty() || suffixes.any { entry.name.endsWith(it, ignoreCase = true) }) &&
            allowed(entry)) files.add(entry)
    }
    return LocalFolderListing(parent, directories.sortedBy { it.name.lowercase() },
        files.sortedByDescending { it.name }, true)
}

private fun canonicalFile(file: File): File? = try {
    file.canonicalFile
} catch (_: IOException) { null }
  catch (_: SecurityException) { null }
