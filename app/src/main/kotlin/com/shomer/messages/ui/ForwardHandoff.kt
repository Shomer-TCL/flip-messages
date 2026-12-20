package com.shomer.messages.ui

import android.content.Context
import android.util.AtomicFile
import com.shomer.messages.data.Repo
import com.shomer.messages.util.Prefs
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Only the capability, not message content, goes into the private Compose Activity intent. */
internal object ForwardHandoff {
    const val EXTRA_TOKEN = "internal_forward_token"
    const val MAX_TEXT = 192 * 1024 // UTF-16 units, not a Binder payload
    const val MAX_PART_BYTES = 64L * 1024 * 1024
    private const val EXPIRY = 24L * 60 * 60 * 1000
    private val tokenPattern = Regex("[a-f0-9]{32}")
    private val partPattern = Regex("fwd_([a-f0-9]{32})_[0-9]{1,2}\\.part")
    private val lock = Any()
    private val active = mutableMapOf<String, Int>()
    private val pruning = mutableSetOf<String>()

    data class State(
        val text: String,
        val attachments: List<Triple<String, String, String>>,
        val recipients: List<String> = emptyList(),
        val query: String = "",
        val mode: Int = -1,
        val start: Int = text.length,
        val end: Int = text.length,
    )

    class TooLarge : IOException()
    fun newToken() = UUID.randomUUID().toString().replace("-", "")

    /** Separate from draft directories and not exported through FileProvider. */
    private fun dir(c: Context) = File(c.noBackupFilesDir, "forward_handoffs")
    private fun meta(c: Context, token: String) = File(dir(c), token)
    private fun partRoot(c: Context) = File(c.filesDir, "parts")

    // Keep the ordinary part paths: an accepted MMS, draft, or compression operation can own them.
    fun part(c: Context, token: String, index: Int): File {
        require(tokenPattern.matches(token) && index in 0..99)
        return File(partRoot(c).apply { mkdirs() }, "fwd_${token}_$index.part")
    }

    fun appendBody(out: StringBuilder, raw: String) {
        val body = raw.trim()
        if (body.isEmpty()) return
        val gap = if (out.isEmpty()) 0 else 2
        if (body.length > MAX_TEXT - out.length - gap) throw TooLarge()
        if (gap != 0) out.append("\n\n")
        out.append(body)
    }

    /** Carrier sizing can accept shrinkable images/video, but storage must still be bounded. */
    fun boundedOutput(output: java.io.OutputStream, limit: Long, overflow: () -> IOException) =
        object : java.io.OutputStream() {
            var remaining = limit
            override fun write(b: Int) {
                if (remaining < 1) throw overflow()
                output.write(b)
                remaining--
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len < 0 || len > remaining) throw overflow()
                output.write(b, off, len)
                remaining -= len
            }
        }

    internal fun encode(out: DataOutputStream, owner: String, state: State) {
        fun str(s: String, maxChars: Int) {
            if (s.length > maxChars) throw TooLarge()
            val bytes = s.toByteArray(Charsets.UTF_8)
            out.writeInt(bytes.size)
            out.write(bytes)
        }
        out.writeInt(1)
        str(owner, 32)
        str(state.text, MAX_TEXT)
        if (state.attachments.size > 10 || state.recipients.size > 250) throw TooLarge()
        out.writeInt(state.attachments.size)
        for ((path, mime, name) in state.attachments) {
            str(path, 1024); str(mime, 256); str(name, 1024)
        }
        out.writeInt(state.recipients.size)
        for (recipient in state.recipients) str(recipient, 512)
        str(state.query, 2048)
        out.writeInt(state.mode); out.writeInt(state.start); out.writeInt(state.end)
    }

    internal fun decode(input: DataInputStream): Pair<String, State> {
        fun str(maxChars: Int): String {
            val length = input.readInt()
            if (length !in 0..maxChars * 4) throw IOException("invalid forward field length")
            val bytes = ByteArray(length)
            input.readFully(bytes)
            return bytes.toString(Charsets.UTF_8).also {
                if (it.length > maxChars || !it.toByteArray(Charsets.UTF_8).contentEquals(bytes))
                    throw IOException("invalid forward field")
            }
        }
        if (input.readInt() != 1) throw IOException("invalid forward version")
        val owner = str(32)
        val text = str(MAX_TEXT)
        val n = input.readInt()
        if (n !in 0..10) throw IOException("invalid forward parts")
        val parts = List(n) { Triple(str(1024), str(256), str(1024)) }
        val r = input.readInt()
        if (r !in 0..250) throw IOException("invalid forward recipients")
        val recipients = List(r) { str(512) }
        val state = State(text, parts, recipients, str(2048), input.readInt(), input.readInt(), input.readInt())
        if (input.read() != -1) throw IOException("invalid forward trailer")
        return owner to state
    }

    private fun write(file: File, owner: String, state: State) {
        file.parentFile?.mkdirs()
        val atom = AtomicFile(file)
        val stream = atom.startWrite()
        try {
            encode(DataOutputStream(stream), owner, state)
            atom.finishWrite(stream)
        } catch (t: Throwable) {
            atom.failWrite(stream)
            throw t
        }
    }

    private fun load(file: File) =
        AtomicFile(file).openRead().use { decode(DataInputStream(it)) }

    fun stage(c: Context, token: String, state: State) = synchronized(lock) {
        require(tokenPattern.matches(token))
        write(meta(c, token), "", state)
    }

    /** A fresh Activity can claim once; only its saved owner can read the snapshot again. */
    fun open(c: Context, token: String, savedOwner: String?): Pair<String, State>? = synchronized(lock) {
        if (!tokenPattern.matches(token) || token in pruning) return@synchronized null
        val file = meta(c, token)
        if (!file.isFile || expired(file, System.currentTimeMillis())) return@synchronized null
        val (oldOwner, state) = load(file)
        val owner = if (oldOwner.isEmpty() && savedOwner == null) newToken()
            else savedOwner?.takeIf { it == oldOwner && tokenPattern.matches(it) } ?: return@synchronized null
        if (oldOwner.isEmpty()) write(file, owner, state)
        else file.setLastModified(System.currentTimeMillis())
        active[token] = (active[token] ?: 0) + 1
        owner to state
    }

    fun save(c: Context, token: String, owner: String, state: State): Boolean = synchronized(lock) {
        if (!tokenPattern.matches(token) || token !in active || token in pruning) return@synchronized false
        val file = meta(c, token)
        if (load(file).first != owner) return@synchronized false
        write(file, owner, state)
        true
    }

    fun close(c: Context, token: String, forget: Boolean) = synchronized(lock) {
        val count = active[token] ?: return@synchronized
        if (count == 1) active.remove(token) else active[token] = count - 1
        if (forget && tokenPattern.matches(token)) AtomicFile(meta(c, token)).delete()
    }

    /** Retire only the original validated forward manifest; journal owns parts until reconciliation. */
    fun retireResolved(c: Context, token: String, owner: String): Boolean = synchronized(lock) {
        if (!tokenPattern.matches(token) || !tokenPattern.matches(owner) || token in pruning)
            return@synchronized false
        val file = meta(c, token)
        fun absent() = listOf(file, File(file.path + ".new"), File(file.path + ".bak")).none(File::exists)
        try {
            if (absent()) return@synchronized true
            if (load(file).first != owner) return@synchronized false
            AtomicFile(file).delete()
            absent()
        } catch (_: Exception) { false }
    }

    /** Used only before a successful launch; no composer can own these files. */
    fun abandon(c: Context, token: String, files: List<File>) = synchronized(lock) {
        if (token in active || !tokenPattern.matches(token)) return@synchronized
        AtomicFile(meta(c, token)).delete()
        files.forEach { it.delete() }
    }

    private fun expired(file: File, now: Long) = file.lastModified() in 1..(now - EXPIRY)

    /** Crashes even before manifest write leave recognizable, bounded-lifetime staged parts. */
    fun pruneLater(context: Context, repo: Repo) {
        val c = context.applicationContext
        repo.scope.launch {
            val now = System.currentTimeMillis()
            val groups = partRoot(c).listFiles().orEmpty().mapNotNull { file ->
                partPattern.matchEntire(file.name)?.groupValues?.get(1)?.let { it to file }
            }.groupBy({ it.first }, { it.second })
            val tokens = groups.keys + dir(c).listFiles().orEmpty().map { it.name.removeSuffix(".bak").removeSuffix(".new") }
                .filter(tokenPattern::matches)
            val prefs = Prefs.get(c)
            for (token in tokens) {
                val files = groups[token].orEmpty()
                val file = meta(c, token)
                val reserved = synchronized(lock) {
                    if (token in active || token in pruning
                        || (file.exists() && !expired(file, now))
                        || File(file.path + ".bak").let { it.exists() && !expired(it, now) }
                        || File(file.path + ".new").let { it.exists() && !expired(it, now) }
                        || files.any { !expired(it, now) }) false
                    else pruning.add(token)
                }
                if (!reserved) continue
                try {
                    for (part in files) {
                        val exact = part.canonicalFile
                        if (!part.isFile || exact != File(partRoot(c).canonicalFile, part.name)) continue
                        if (repo.db.parts().countByPath(part.absolutePath) != 0 ||
                            (exact.path != part.absolutePath && repo.db.parts().countByPath(exact.path) != 0)) continue
                        prefs.ifNoDraftPartReference(part.absolutePath) {
                            prefs.ifNoDraftPartReference(exact.path) {
                                PrivateComposeAdmissionStore.journal(c).ifUnownedPart(part.name) { part.delete() }
                            }
                        }
                    }
                    AtomicFile(file).delete()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // If Room or storage is unavailable, keep the candidate for the next startup.
                } finally {
                    synchronized(lock) { pruning.remove(token) }
                }
            }
        }
    }
}
