package com.shomer.messages.ui

import java.util.Locale

/** MIME values are data, not instructions. MMS control parts must never be
 * supplied by a file picker. Plain/HTML files need binary transport because
 * Android's MMS provider treats these two MIME values as message body text. */
internal object DocumentAttachmentPolicy {
    const val BINARY = "application/octet-stream"
    private val token = Regex("[a-z0-9][a-z0-9!#$%&'+.^_\\x60|~-]{0,126}")
    private val suffix = Regex("[A-Za-z0-9]{1,16}")

    fun concrete(raw: String?): String? {
        val mime = raw?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: return null
        val pieces = mime.split('/')
        return mime.takeIf { pieces.size == 2 && pieces.all(token::matches) }
    }

    fun blocked(mime: String) = mime == "application/smil" || mime.startsWith("multipart/") ||
        mime.startsWith("application/vnd.wap.multipart.") || mime == "application/vnd.wap.mms-message" ||
        mime.startsWith("application/vnd.oma.drm.")

    fun transport(declared: String?, inferred: String?): String? {
        val raw = concrete(declared)
        val guessed = concrete(inferred)
        val mime = if (raw == null || raw == BINARY) guessed ?: BINARY else raw
        if (blocked(mime)) return null
        return if (mime == "text/plain" || mime == "text/html") BINARY else mime
    }

    fun extensionOf(name: String?) = name.orEmpty().substringAfterLast('.', "")
        .takeIf(suffix::matches)?.lowercase(Locale.ROOT)

    // MMS content-location and SMIL references need a safe, nonempty basename.
    // Preserve a document's actual suffix when the system has no MIME mapping.
    fun label(display: String?, extension: String, used: Collection<String> = emptyList()): String {
        val leaf = display.orEmpty().substringAfterLast('/').substringAfterLast('\\')
        val base = (if (extensionOf(leaf) != null) leaf.substringBeforeLast('.') else leaf)
            .replace(Regex("[^A-Za-z0-9 _.-]"), "_").trim(' ', '.').take(60).trimEnd(' ', '.')
            .ifBlank { "attachment" }
        val reserved = used.map { it.substringBeforeLast('.').lowercase(Locale.ROOT) }.toSet() + setOf("smil", "text_0", "text_body")
        var candidate = base
        var index = 2
        while (candidate.lowercase(Locale.ROOT) in reserved) candidate = "$base-${index++}"
        return candidate + extension
    }
}
