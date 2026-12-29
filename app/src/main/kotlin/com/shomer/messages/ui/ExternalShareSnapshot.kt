package com.shomer.messages.ui

import android.content.Context
import android.util.AtomicFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

/** The bundle owns an unguessable, app-generated capability, not the externally
 * supplied text, URI state or attachment metadata. Never accept it from an Intent. */
internal object ExternalShareSnapshot {
    const val BUNDLE_KEY = "compose.external_checkpoint"
    private const val LIFETIME = 24 * 60 * 60 * 1000L
    private val tokenPattern = Regex("[a-f0-9]{32}")
    private val hashPattern = Regex("[a-f0-9]{64}")
    private const val RETIRED = 0
    private const val MAX_LINKED_RECOVERIES = 32
    private const val MAX_SCANNED_CHECKPOINTS = 128

    internal fun expiredAt(linked: Boolean, modified: Long, now: Long): Boolean =
        !linked && modified in 1..(now - LIFETIME)

    data class State(val editor: ForwardHandoff.State, val handled: Set<String>,
                     val finished: Boolean, val needsTarget: Boolean,
                     val rejectedOwner: ComposeAdmissionJournal.Owner? = null)

    private fun validLink(owner: ComposeAdmissionJournal.Owner, receipt: String): Boolean =
        owner.checkpoint != receipt && when (owner.kind) {
            ComposeAdmissionJournal.Kind.THREAD -> false
            ComposeAdmissionJournal.Kind.DRAFT -> owner.generation >= 0L &&
                owner.checkpoint.isEmpty() && owner.forwardOwner.isEmpty()
            ComposeAdmissionJournal.Kind.EXTERNAL -> owner.generation == 0L &&
                tokenPattern.matches(owner.checkpoint) && owner.forwardOwner.isEmpty()
            ComposeAdmissionJournal.Kind.FORWARD -> owner.generation == 0L &&
                tokenPattern.matches(owner.checkpoint) && tokenPattern.matches(owner.forwardOwner)
        }

    private fun dir(c: Context) = File(c.noBackupFilesDir, "external_share_checkpoints")
    private fun file(c: Context, token: String) = AtomicFile(File(dir(c), token))

    internal fun encode(out: DataOutputStream, token: String, state: State) {
        require(tokenPattern.matches(token) && state.handled.size <= 64 && state.handled.all(hashPattern::matches))
        val link = state.rejectedOwner
        require(link == null || validLink(link, token))
        out.writeInt(if (link == null) 1 else 2)
        if (link != null) {
            out.writeUTF(link.kind.name); out.writeLong(link.generation)
            out.writeUTF(link.checkpoint); out.writeUTF(link.forwardOwner)
        }
        out.writeBoolean(state.finished)
        out.writeBoolean(state.needsTarget)
        out.writeInt(state.handled.size)
        state.handled.forEach(out::writeUTF)
        ForwardHandoff.encode(out, token, state.editor)
    }

    internal fun decode(input: DataInputStream, token: String): State {
        val version = input.readInt()
        if (!tokenPattern.matches(token) || version !in 1..2) throw IOException("invalid share checkpoint")
        val link = if (version == 2) ComposeAdmissionJournal.Owner(
            ComposeAdmissionJournal.Kind.valueOf(input.readUTF()), input.readLong(), input.readUTF(), input.readUTF()
        ).also { if (!validLink(it, token)) throw IOException("invalid rejected editor link") } else null
        val finished = input.readBoolean()
        val needsTarget = input.readBoolean()
        val count = input.readInt()
        if (count !in 0..64) throw IOException("invalid share URI count")
        val handled = buildSet {
            repeat(count) {
                val hash = input.readUTF()
                if (!hashPattern.matches(hash) || !add(hash)) throw IOException("invalid share URI hash")
            }
        }
        val (owner, editor) = ForwardHandoff.decode(input)
        if (owner != token) throw IOException("wrong share owner")
        return State(editor, handled, finished, needsTarget, link)
    }

    @Synchronized
    fun save(c: Context, state: State, token: String = ForwardHandoff.newToken()): String {
        require(tokenPattern.matches(token))
        val atom = file(c, token)
        if (retired(atom)) throw IOException("Checkpoint already retired")
        val previous = if (atom.baseFile.exists()) atom.openRead().use { decode(DataInputStream(it), token) } else null
        if (previous?.rejectedOwner != null && state.rejectedOwner != null &&
            previous.rejectedOwner != state.rejectedOwner) throw IOException("Wrong rejected editor owner")
        val payload = state.copy(rejectedOwner = previous?.rejectedOwner ?: state.rejectedOwner)
        if (payload.rejectedOwner != null && previous?.rejectedOwner == null) {
            val tokens = checkpointTokens(c)
            if (tokens.size >= MAX_SCANNED_CHECKPOINTS ||
                tokens.count { format(file(c, it)) == 2 } >= MAX_LINKED_RECOVERIES)
                throw IOException("Linked draft recovery storage full")
        }
        val output = atom.startWrite()
        try {
            encode(DataOutputStream(output), token, payload)
            output.fd.sync()
        } catch (e: Exception) {
            atom.failWrite(output)
            throw e
        }
        atom.finishWrite(output)
        check(readOwned(c, token) == payload)
        return token
    }

    /**
     * The old opaque receipt becomes the replacement session capability.
     * Do not release old custody until this exact owner-bound snapshot is
     * readable. A retry after interruption may not overwrite a linked editor.
     */
    @Synchronized
    fun establishRejectedLink(c: Context, owner: ComposeAdmissionJournal.Owner, receipt: String,
                              exact: State): Boolean = try {
        if (!tokenPattern.matches(receipt) || !validLink(owner, receipt)) false
        else {
            val atom = file(c, receipt)
            val expected = exact.copy(rejectedOwner = owner)
            if (atom.baseFile.exists()) readOwned(c, receipt) == expected
            else save(c, expected, receipt) == receipt
        }
    } catch (_: Exception) { false }

    /** Presence, even if unreadable, means an interrupted named transfer must not be bypassed. */
    @Synchronized
    fun hasRejectedLinkCandidate(c: Context, receipt: String): Boolean {
        if (!tokenPattern.matches(receipt)) return false
        val path = file(c, receipt).baseFile
        return listOf(path, File(path.path + ".new"), File(path.path + ".bak")).any(File::exists)
    }

    @Synchronized
    fun followRejected(c: Context, owner: ComposeAdmissionJournal.Owner, receipt: String): State? =
        if (!validLink(owner, receipt)) null
        else runCatching { readOwned(c, receipt)?.takeIf { it.rejectedOwner == owner } }.getOrNull()

    /** A stable Activity session can inspect its checkpoint without consuming the only copy. */
    @Synchronized
    fun readOwned(c: Context, token: String): State? {
        if (!tokenPattern.matches(token)) return null
        val atom = file(c, token)
        return when (format(atom)) {
            RETIRED -> null
            1 -> if (expiredAt(false, atom.baseFile.lastModified(), System.currentTimeMillis())) null
                else atom.openRead().use { decode(DataInputStream(it), token) }
            2 -> atom.openRead().use { decode(DataInputStream(it), token) }
            else -> throw IOException("Invalid checkpoint format")
        }
    }

    private fun retired(atom: AtomicFile): Boolean =
        try {
            atom.openRead().use { DataInputStream(it).readInt() == RETIRED }
        } catch (e: java.io.FileNotFoundException) {
            val path = atom.baseFile
            if (path.exists() || File(path.path + ".new").exists() || File(path.path + ".bak").exists()) throw e
            false
        }

    private fun checkpointTokens(c: Context): Set<String> {
        val directory = dir(c)
        val entries = directory.listFiles()
        if (entries == null && directory.exists()) throw IOException("Cannot list share checkpoints")
        return entries.orEmpty().map { it.name.removeSuffix(".bak").removeSuffix(".new") }
            .filter(tokenPattern::matches).toSet()
    }

    private fun format(atom: AtomicFile): Int = atom.openRead().use {
        DataInputStream(it).readInt().also { value ->
            if (value !in RETIRED..2) throw IOException("Invalid checkpoint format")
        }
    }

    /** Ordinary share cleanup cannot dispose of an owner-bound durable draft. */
    @Synchronized
    fun isLinked(c: Context, token: String): Boolean = tokenPattern.matches(token) &&
        runCatching { format(file(c, token)) == 2 }.getOrDefault(false)

    /** Read once; only this Activity's saved checkpoint can restore it. */
    @Synchronized
    fun claim(c: Context, token: String): State? {
        if (!tokenPattern.matches(token)) return null
        val atom = file(c, token)
        if (retired(atom)) return null
        // A linked editor has no single reader while recovering its old task;
        // only the non-consuming, owner-bound path may open it.
        if (atom.baseFile.exists() && atom.openRead().use {
                DataInputStream(it).readInt() == 2
            }) return null
        return try {
            if (atom.baseFile.lastModified() in 1..(System.currentTimeMillis() - LIFETIME)) return null
            atom.openRead().use { decode(DataInputStream(it), token) }
        } finally {
            atom.delete()
        }
    }

    @Synchronized
    fun discard(c: Context, token: String) {
        if (tokenPattern.matches(token)) {
            val atom = file(c, token)
            if (runCatching { format(atom) == 1 }.getOrDefault(false)) atom.delete()
        }
    }

    @Synchronized
    fun retireResolved(c: Context, token: String): Boolean {
        if (!tokenPattern.matches(token)) return false
        val atom = file(c, token)
        return try {
            if (retired(atom)) return true
            val output = atom.startWrite()
            try {
                DataOutputStream(output).writeInt(RETIRED)
                output.fd.sync()
            } catch (e: Exception) {
                atom.failWrite(output)
                throw e
            }
            atom.finishWrite(output)
            // A stable tombstone blocks a late onSaveInstanceState from a
            // replaced Activity even after the durable receipt is released.
            retired(atom)
        } catch (_: Exception) { false }
    }

    /**
     * Linked editors can outlive the old receipt. Serialize private writes
     * with the direct-part unlink across that custody transfer.
     */
    @Synchronized
    fun ifNoLinkedReference(c: Context, part: String, unlink: () -> Boolean): Boolean = try {
        val tokens = checkpointTokens(c)
        if (tokens.size > MAX_SCANNED_CHECKPOINTS) false
        else {
            val source = File(File(c.filesDir, "parts").canonicalFile, part)
            val owned = tokens.any { token ->
                format(file(c, token)) == 2 &&
                    (readOwned(c, token) ?: throw IOException("Linked checkpoint unreadable"))
                        .editor.attachments.any { File(it.first).canonicalFile == source }
            }
            !owned && unlink()
        }
    } catch (_: Exception) { false }

    @Synchronized
    fun prune(c: Context) {
        val now = System.currentTimeMillis()
        val tokens = runCatching { checkpointTokens(c) }.getOrNull() ?: return
        tokens.forEach { token ->
            val atom = file(c, token)
            // A missing or unreadable authoritative base is never evidence
            // that every file in this AtomicFile family is disposable.
            val version = runCatching { format(atom) }.getOrNull() ?: return@forEach
            if (expiredAt(version == 2, atom.baseFile.lastModified(), now)) atom.delete()
        }
    }
}
