package com.shomer.messages.ui

import android.content.Context
import android.util.AtomicFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/** Independent, non-consuming editor checkpoint for the single admitted compose attempt. */
internal class ComposeAdmissionEditor(context: Context, private val journal: ComposeAdmissionJournal) {
    private val app = context.applicationContext
    private val dir = File(app.noBackupFilesDir, "compose_admission_editors")

    fun prepare(owner: ComposeAdmissionJournal.Owner, token: String, destination: Long,
                state: ForwardHandoff.State):
        ComposeAdmissionJournal.Entry? {
        val snapshot = state.copy(attachments = state.attachments.toList(), recipients = state.recipients.toList())
        val names = partNames(snapshot) ?: return null
        val editor = ForwardHandoff.newToken()
        val entry = ComposeAdmissionJournal.Entry(owner, token, editor, names, destination = destination)
        val prepared = journal.prepare(entry) {
            partNames(snapshot) == entry.parts && write(editor, snapshot)
        }
        if (!prepared) {
            // A failed write may have landed. An unresolved or unreadable
            // journal must not authorize deleting our only recovery copy.
            journal.ifUnownedEditor(editor) { file(editor).delete(); true }
            return null
        }
        return entry
    }

    /** Reads rather than consumes. An unknown-outcome editor can be inspected repeatedly. */
    fun read(entry: ComposeAdmissionJournal.Entry): ForwardHandoff.State? =
        readFile(entry.editor)?.second?.takeIf { state ->
            // Absolute file paths stay private; compare to the bounded custody manifest.
            state.attachments.map { File(it.first).name } == entry.parts
        }

    fun readEditable(entry: ComposeAdmissionJournal.Entry): ForwardHandoff.State? =
        read(entry)?.takeIf { partNames(it) == entry.parts }

    fun discardSettled(editor: String) {
        journal.ifUnownedEditor(editor) { file(editor).delete(); true }
    }

    /** The writer is called only after journal capacity and owner checks. */
    private fun write(editor: String, state: ForwardHandoff.State): Boolean {
        val atom = file(editor)
        val output = atom.startWrite()
        try {
            ForwardHandoff.encode(DataOutputStream(output), editor, state)
            output.fd.sync()
        } catch (e: Exception) {
            atom.failWrite(output)
            throw e
        }
        atom.finishWrite(output)
        // For example, a rename failure may be logged rather than raised.
        return readFile(editor) == (editor to state)
    }

    private fun readFile(editor: String): Pair<String, ForwardHandoff.State>? = runCatching {
        file(editor).openRead().use { input ->
            require(input.channel.size() in 1L..MAX_BYTES)
            ForwardHandoff.decode(DataInputStream(input))
                .takeIf { it.first == editor }
        }
    }.getOrNull()

    private fun partNames(state: ForwardHandoff.State): List<String>? {
        val parts = File(app.filesDir, "parts").canonicalFile
        return state.attachments.map { (path, _, _) ->
            val file = ComposeAttachments.ownedPart(app, path) ?: return null
            if (file != File(parts, file.name) || file.length() <= 0) return null
            file.name
        }
    }

    private fun file(editor: String): AtomicFile {
        require(editor.matches(Regex("[a-f0-9]{32}")))
        return AtomicFile(File(dir, editor))
    }

    private companion object { const val MAX_BYTES = 2L * 1024L * 1024L }
}
