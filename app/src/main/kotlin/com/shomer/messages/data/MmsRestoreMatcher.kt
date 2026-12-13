package com.shomer.messages.data

import java.io.InputStream
import java.security.MessageDigest

/** Merge evidence, not a carrier identity. Dates only narrow the candidates. */
internal object MmsRestoreMatcher {
    data class Slot(val second: Long, val outgoing: Boolean)
    data class People(val sender: String?, val recipients: Set<String>)
    data class Part(val mime: String, val bytes: Long, val sha256: String)
    data class Content(val people: People, val body: String, val parts: List<Part>)

    fun people(outgoing: Boolean, from: List<String>, to: List<String>, own: Set<String>,
               normalize: (String) -> String): People? {
        fun keys(values: List<String>) = values.filterNot(MmsContentPolicy::unresolved)
            .map(normalize).filter(String::isNotBlank).toSet()
        val recipients = keys(to)
        if (outgoing) {
            if (recipients.isEmpty()) return null
            return People(null, recipients)
        }
        val sender = keys(from).singleOrNull() ?: return null
        return People(sender, recipients - sender - own)
    }

    fun content(people: People, body: String, parts: List<Part>): Content? {
        if (body.isBlank() && parts.isEmpty()) return null
        // Ignore provider-assigned filenames, but preserve attachment order
        // and multiplicity. Comparing sizes alone is not enough.
        return Content(people, body.takeUnless(String::isBlank).orEmpty(), parts.toList())
    }

    fun digestPart(input: InputStream, mime: String, maximum: Long, expected: Long? = null,
                   onBytes: (Int) -> Unit = {}): Part? {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (n == 0 || n > maximum - total) return null
            onBytes(n)
            hash.update(buffer, 0, n)
            total += n
        }
        if (total == 0L || expected != null && total != expected) return null
        return Part(MmsContentPolicy.partKind(mime), total, hash.digest().joinToString("") { "%02x".format(it) })
    }

    data class Match(val id: Long, val unique: Boolean)

    /** Only existing rows count: one phone copy can satisfy one backup record. */
    class Copies {
        private val pending = HashMap<Content, ArrayDeque<Long>>()

        fun isEmpty(): Boolean = pending.isEmpty()

        fun add(id: Long, content: Content) {
            pending.getOrPut(content) { ArrayDeque() }.addLast(id)
        }

        fun take(content: Content): Long? = takeMatch(content)?.id

        fun takeMatch(content: Content): Match? {
            val rows = pending[content] ?: return null
            val unique = rows.size == 1
            val id = rows.removeFirst()
            if (rows.isEmpty()) pending.remove(content)
            return Match(id, unique)
        }
    }
}
