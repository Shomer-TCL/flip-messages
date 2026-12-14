package com.shomer.messages.ui

import android.content.Context
import android.util.AtomicFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** Lightweight Android storage bridge; use off the main thread. No editor body goes in this file. */
internal object PrivateComposeAdmissionStore {
    private val lock = Any()

    fun journal(context: Context): ComposeAdmissionJournal {
        val path = File(context.applicationContext.noBackupFilesDir, "compose_admissions")
        val atom = AtomicFile(path)
        return ComposeAdmissionJournal(object : ComposeAdmissionJournal.Store {
            override fun read(): List<ComposeAdmissionJournal.Entry> {
                val stream = try {
                    atom.openRead()
                } catch (e: FileNotFoundException) {
                    if (path.exists() || File(path.path + ".bak").exists() ||
                        File(path.path + ".new").exists()) throw e
                    return emptyList()
                }
                return stream.use {
                    if (it.channel.size() !in 1L..ComposeAdmissionJournal.MAX_BYTES.toLong())
                        throw IOException("Compose admission journal size")
                    ComposeAdmissionJournal.decode(DataInputStream(it))
                }
            }

            override fun replace(entries: List<ComposeAdmissionJournal.Entry>) {
                val output = atom.startWrite()
                try {
                    ComposeAdmissionJournal.encode(DataOutputStream(output), entries)
                    output.fd.sync()
                } catch (e: Exception) {
                    atom.failWrite(output)
                    throw e
                }
                atom.finishWrite(output)
                // Android's finishWrite can log rather than throw when rename
                // fails. Confirm the new authority is readable before issuing it.
                check(read() == entries)
            }
        }, lock) { name, unlink ->
            ExternalShareSnapshot.ifNoLinkedReference(context.applicationContext, name, unlink)
        }
    }
}
