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

    data class State(val editor: ForwardHandoff.State, val handled: Set<String>,
                     val finished: Boolean, val needsTarget: Boolean)

    private fun dir(c: Context) = File(c.noBackupFilesDir, "external_share_checkpoints")
    private fun file(c: Context, token: String) = AtomicFile(File(dir(c), token))

    internal fun encode(out: DataOutputStream, token: String, state: State) {
        require(tokenPattern.matches(token) && state.handled.size <= 64 && state.handled.all(hashPattern::matches))
        out.writeInt(1)
        out.writeBoolean(state.finished)
        out.writeBoolean(state.needsTarget)
        out.writeInt(state.handled.size)
        state.handled.forEach(out::writeUTF)
        ForwardHandoff.encode(out, token, state.editor)
    }

    internal fun decode(input: DataInputStream, token: String): State {
        if (!tokenPattern.matches(token) || input.readInt() != 1) throw IOException("invalid share checkpoint")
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
        return State(editor, handled, finished, needsTarget)
    }

    @Synchronized
    fun save(c: Context, state: State): String {
        val token = ForwardHandoff.newToken()
        val atom = file(c, token)
        val output = atom.startWrite()
        try {
            encode(DataOutputStream(output), token, state)
            atom.finishWrite(output)
        } catch (e: Exception) {
            atom.failWrite(output)
            atom.delete()
            throw e
        }
        return token
    }

    /** Read once; only this Activity's saved checkpoint can restore it. */
    @Synchronized
    fun claim(c: Context, token: String): State? {
        if (!tokenPattern.matches(token)) return null
        val atom = file(c, token)
        return try {
            if (atom.baseFile.lastModified() in 1..(System.currentTimeMillis() - LIFETIME)) return null
            atom.openRead().use { decode(DataInputStream(it), token) }
        } finally {
            atom.delete()
        }
    }

    @Synchronized
    fun discard(c: Context, token: String) {
        if (tokenPattern.matches(token)) file(c, token).delete()
    }

    @Synchronized
    fun prune(c: Context) {
        val cutoff = System.currentTimeMillis() - LIFETIME
        dir(c).listFiles().orEmpty().forEach { candidate ->
            val token = candidate.name.removeSuffix(".new").removeSuffix(".bak")
            if (tokenPattern.matches(token) && candidate.isFile && candidate.lastModified() in 1..cutoff)
                candidate.delete()
        }
    }
}
