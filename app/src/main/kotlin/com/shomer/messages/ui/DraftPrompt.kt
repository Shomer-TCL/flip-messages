package com.shomer.messages.ui


/** Draft attachments, kept per chat next to the draft text. */
object DraftPrompt {
    /** Attachments of a draft, stored as path\u0001mime\u0001name per line. */
    fun encode(list: List<Triple<String, String, String>>) =
        list.joinToString("\n") { "${it.first}\u0001${it.second}\u0001${it.third}" }
    private fun parse(line: String): Triple<String, String, String>? =
        line.split('\u0001').takeIf { it.size == 3 && it[0].isNotBlank() }
            ?.let { Triple(it[0], it[1], it[2]) }

    fun decode(s: String): List<Triple<String, String, String>> =
        s.lineSequence().mapNotNull(::parse).filter { java.io.File(it.first).exists() }.toList()

    /** Archive export must not silently drop missing or malformed attachments. */
    internal fun references(s: String): List<Triple<String, String, String>> =
        if (s.isEmpty()) emptyList() else s.lineSequence().map {
            parse(it) ?: throw com.shomer.messages.data.DraftBackup.Incomplete()
        }.toList()
}
