package com.shomer.messages.ui

internal data class CameraPending(val name: String, val owner: String) {
    val video: Boolean get() = name.endsWith(".mp4")

    companion object {
        private val validName = Regex("capture_[A-Za-z0-9_-]{1,80}\\.(jpg|mp4)")
        // Pending grants are never durable attachments. Allow plenty of time for
        // legitimate reopen before removing abandoned launches on a later use.
        fun expired(lastModified: Long, now: Long): Boolean =
            lastModified > 0 && now > lastModified && now - lastModified > 7L * 24 * 60 * 60 * 1000

        fun validate(name: String, owner: String): CameraPending? =
            if (validName.matches(name) && owner.isNotBlank()) CameraPending(name, owner) else null
    }
}
