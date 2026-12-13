package com.shomer.messages.data

import android.content.Context
import android.net.Uri
import android.provider.Telephony
import com.shomer.messages.util.PhoneUtils
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException

/** Read-only candidate index for additive backup restore. It never changes native rows. */
internal class NativeMmsRestoreIndex(
    context: Context,
    private val own: Set<String>,
    slots: Set<MmsRestoreMatcher.Slot>,
    private val checkActive: () -> Unit
) {
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    private val rows = HashMap<MmsRestoreMatcher.Slot, MutableList<Long>>()
    private val matched = HashMap<MmsRestoreMatcher.Slot, MmsRestoreMatcher.Copies>()

    init {
        if (slots.isNotEmpty()) {
            val min = slots.minOf { it.second }.toString()
            val max = slots.maxOf { it.second }.toString()
            resolver.query(Telephony.Mms.CONTENT_URI,
                arrayOf("date", "msg_box", "_id", "m_type", "sub"),
                "date >= ? AND date <= ?", arrayOf(min, max), "_id ASC")?.use { cursor ->
                while (cursor.moveToNext()) {
                    checkActive()
                    val outgoing = cursor.getInt(1) == Telephony.Mms.MESSAGE_BOX_SENT && cursor.getInt(3) == 128
                    val incoming = cursor.getInt(1) == Telephony.Mms.MESSAGE_BOX_INBOX && cursor.getInt(3) == 132
                    if (!outgoing && !incoming || !cursor.getString(4).isNullOrBlank()) continue
                    val slot = MmsRestoreMatcher.Slot(cursor.getLong(0), outgoing)
                    if (slot !in slots) continue
                    rows.getOrPut(slot) { ArrayList() }.add(cursor.getLong(2))
                }
            } ?: throw StoreUnavailable()
        }
    }

    class StoreUnavailable : IOException()

    fun mayHave(slot: MmsRestoreMatcher.Slot): Boolean = slot in rows || slot in matched

    data class Evidence(val id: Long, val unique: Boolean, val fingerprint: String?)
    private val fingerprints = HashMap<Long, String>()

    fun takeMatch(slot: MmsRestoreMatcher.Slot, content: MmsRestoreMatcher.Content): Evidence? {
        val index = matched.getOrPut(slot) {
            MmsRestoreMatcher.Copies().also { copies ->
                rows.remove(slot).orEmpty().forEach { id ->
                    checkActive()
                    val before = ProviderMessageIdentity.read(app, true, id)?.fingerprint
                    readContent(id, slot.outgoing)?.let {
                        copies.add(id, it)
                        if (before != null && before == ProviderMessageIdentity.read(app, true, id)?.fingerprint) {
                            fingerprints[id] = before
                        }
                    }
                }
            }
        }
        val match = index.takeMatch(content)
        if (index.isEmpty()) matched.remove(slot)
        return match?.let { Evidence(it.id, it.unique, fingerprints.remove(it.id)) }
    }

    private fun readContent(id: Long, outgoing: Boolean): MmsRestoreMatcher.Content? {
        // The archive stores displayed text, not the raw MMS subject. Only
        // plain-body rows were indexed, so a partial title cannot match.
        return try {
            val from = ArrayList<String>()
            val to = ArrayList<String>()
            (resolver.query(Uri.parse("content://mms/$id/addr"), arrayOf("address", "type"),
                null, null, null) ?: return null).use { cursor ->
                var count = 0
                while (cursor.moveToNext()) {
                    checkActive()
                    if (++count > 256) return null
                    val address = cursor.getString(0) ?: continue
                    when (cursor.getInt(1)) {
                        137 -> from.add(address)
                        151, 130, 129 -> to.add(address)
                    }
                }
            }
            val people = MmsRestoreMatcher.people(outgoing, from, to, own, PhoneUtils::normalize)
                ?: return null
            val body = ArrayList<String>()
            val binary = ArrayList<MmsRestoreMatcher.Part>()
            var usedText = 0
            var remainingBinary = 32L * 1024 * 1024
            (resolver.query(Uri.parse("content://mms/$id/part"),
                arrayOf("_id", "ct", "text", "chset"), null, null, "_id ASC") ?: return null).use { cursor ->
                var count = 0
                while (cursor.moveToNext()) {
                    checkActive()
                    if (++count > 256) return null
                    val part = Uri.parse("content://mms/part/${cursor.getLong(0)}")
                    val mime = cursor.getString(1) ?: return null
                    when (MmsContentPolicy.partKind(mime)) {
                        "application/smil" -> Unit
                        "text/plain" -> {
                            val room = 262_144 - usedText
                            val text = cursor.getString(2)?.takeIf(String::isNotEmpty)
                                ?: readPlainText(part, cursor.getInt(3), room) ?: return null
                            if (text.length > room) return null
                            usedText += text.toByteArray(Charsets.UTF_8).size
                            if (usedText > 262_144) return null
                            if (text.isNotBlank()) body.add(text)
                        }
                        else -> {
                            val fingerprint = (resolver.openInputStream(part) ?: return null).use {
                                MmsRestoreMatcher.digestPart(it, mime, remainingBinary) { checkActive() }
                            } ?: return null
                            remainingBinary -= fingerprint.bytes
                            binary.add(fingerprint)
                        }
                    }
                }
            }
            MmsRestoreMatcher.content(people, body.joinToString("\n"), binary)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun readPlainText(uri: Uri, charset: Int, limit: Int): String? {
        if (charset != 106 && charset != 0) return null
        val stream = resolver.openInputStream(uri) ?: return null
        val buffer = ByteArray(4096)
        val bytes = ByteArrayOutputStream()
        stream.use {
            while (true) {
                checkActive()
                val n = it.read(buffer)
                if (n < 0) break
                if (n == 0 || n > limit - bytes.size()) return null
                bytes.write(buffer, 0, n)
            }
        }
        return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
    }
}
