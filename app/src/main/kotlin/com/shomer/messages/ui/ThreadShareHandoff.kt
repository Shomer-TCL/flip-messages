package com.shomer.messages.ui

import android.content.Context
import com.shomer.messages.data.ConversationEntity
import com.shomer.messages.data.Repo
import com.shomer.messages.util.AttachLimits
import com.shomer.messages.util.Prefs
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** One durable share per exact conversation. Payload and copies never cross Binder. */
internal object ThreadShareHandoff {
    const val EXTRA_TOKEN = "thread_share_token"
    const val MAX_TEXT = 192 * 1024
    const val MAX_PART_BYTES = 64L * 1024 * 1024
    private const val KEEP_FREE = 8L * 1024 * 1024
    private val tokenPattern = Regex("[a-f0-9]{32}")
    private val partPattern = Regex("sharethread_([a-f0-9]{32})_([0-9])\\.part")

    data class Pending(val token: String, val raw: String, val text: String, val parts: List<Triple<String, String, String>>)
    class Unavailable : IOException()
    class TooLarge : IOException()
    class AlreadyPending : IOException()

    private fun identity(c: ConversationEntity) =
        forwardFingerprint(c.convoKey, c.addresses, c.isGroup.toString())

    fun sameDestination(a: ConversationEntity, b: ConversationEntity): Boolean =
        a.id == b.id && !b.hidden && identity(a) == identity(b)

    private fun root(c: Context) = File(c.filesDir, "parts")

    internal fun validateFields(text: String, count: Int) {
        if (text.length > MAX_TEXT || count !in 0..AttachLimits.MAX_ITEMS) throw TooLarge()
        if (text.isBlank() && count == 0) throw Unavailable()
    }

    fun fits(c: Context, parts: List<Triple<String, String, String>>): Boolean {
        val selected = ArrayList<Triple<String, String, String>>()
        var remaining = MAX_PART_BYTES
        for (item in parts) {
            val bytes = ComposeAttachments.ownedPart(c, item.first)?.length() ?: return false
            if (bytes !in 1..remaining || !AttachLimits.fits(c, selected, item.second, bytes)) return false
            remaining -= bytes
            selected.add(item)
        }
        return true
    }

    suspend fun stage(c: Context, target: ConversationEntity, text: String,
                      parts: List<Triple<String, String, String>>): Pending = withContext(Dispatchers.IO) {
        validateFields(text, parts.size)
        if (target.hidden || !fits(c, parts)) throw TooLarge()
        val prefs = Prefs.get(c)
        if (prefs.pendingThreadShare(target.id) != null) throw AlreadyPending()
        val dir = root(c).apply { mkdirs() }
        val token = UUID.randomUUID().toString().replace("-", "")
        val copies = ArrayList<Triple<String, String, String>>()
        var remaining = minOf(MAX_PART_BYTES, (dir.usableSpace - KEEP_FREE).coerceAtLeast(0))
        var registered = false
        try {
            for ((i, item) in parts.withIndex()) {
                coroutineContext.ensureActive()
                val source = ComposeAttachments.ownedPart(c, item.first) ?: throw Unavailable()
                val size = source.length()
                if (size !in 1..remaining) throw TooLarge()
                val copy = File(dir, "sharethread_${token}_$i.part")
                if (!copy.createNewFile()) throw Unavailable()
                val mime = item.second.take(256)
                if (mime.any { it.isISOControl() }) { copy.delete(); throw Unavailable() }
                val name = item.third.take(512).map { if (it.isISOControl()) '_' else it }.joinToString("")
                copies.add(Triple(copy.absolutePath, mime, name))
                val copied = copy.outputStream().use { out ->
                    source.inputStream().use { it.copyTo(ForwardHandoff.boundedOutput(out, size, ::TooLarge)) }
                        .also { out.fd.sync() }
                }
                if (copied != size) throw Unavailable()
                remaining -= size
            }
            val encoded = JSONObject().put("chat", identity(target)).put("body", text)
                .put("parts", JSONArray().apply {
                    copies.forEach { put(JSONArray().put(it.second).put(it.third)) }
                }).toString()
            val raw = "$token:$encoded"
            coroutineContext.ensureActive()
            if (!prefs.stageThreadShare(target.id, raw)) throw AlreadyPending()
            registered = true
            Pending(token, raw, text, copies)
        } finally {
            if (!registered) copies.forEach { File(it.first).delete() }
        }
    }

    fun pending(c: Context, target: ConversationEntity, token: String? = null): Pending? {
        val raw = Prefs.get(c).pendingThreadShare(target.id) ?: return null
        val actual = raw.substringBefore(':')
        if (!tokenPattern.matches(actual) || token != null && token != actual) return null
        return runCatching {
            val obj = JSONObject(raw.substringAfter(':'))
            if (target.hidden || obj.getString("chat") != identity(target)) return null
            val text = obj.getString("body")
            val entries = obj.getJSONArray("parts")
            validateFields(text, entries.length())
            val parts = List(entries.length()) { i ->
                val e = entries.getJSONArray(i)
                val file = File(root(c), "sharethread_${actual}_$i.part")
                Triple(file.absolutePath, e.getString(0), e.getString(1))
            }
            Pending(actual, raw, text, parts)
        }.getOrNull()
    }

    fun discard(c: Context, id: Long, item: Pending): Boolean {
        if (!Prefs.get(c).clearThreadShare(id, item.raw)) return false
        item.parts.forEach { ComposeAttachments.ownedPart(c, it.first)?.delete() }
        return true
    }

    /** Only generated unowned files. Never expire a durable pending share or a real draft. */
    fun pruneLater(context: Context, repo: Repo) {
        val c = context.applicationContext
        repo.scope.launch {
            val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
            val dir = root(c)
            val canonical = dir.canonicalFile
            val prefs = Prefs.get(c)
            for (file in dir.listFiles().orEmpty()) {
                val token = partPattern.matchEntire(file.name)?.groupValues?.get(1) ?: continue
                try {
                    val exact = file.canonicalFile
                    if (!file.isFile || exact != File(canonical, file.name) ||
                        file.lastModified() !in 1..cutoff || prefs.isThreadShareStaged(token)) continue
                    if (repo.db.parts().countByPath(file.absolutePath) == 0 &&
                        (exact.path == file.absolutePath || repo.db.parts().countByPath(exact.path) == 0)) {
                        prefs.ifNoDraftPartReference(file.absolutePath) {
                            prefs.ifNoDraftPartReference(exact.path) {
                                !prefs.isThreadShareStaged(token) && file.delete()
                            }
                        }
                    }
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { /* keep for the next startup */ }
            }
        }
    }
}
