package com.shomer.messages.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import com.shomer.messages.R
import com.shomer.messages.data.ConversationEntity
import com.shomer.messages.data.ForwardWriteEvidence
import com.shomer.messages.data.MessageEntity
import com.shomer.messages.data.PartEntity
import com.shomer.messages.data.Repo
import java.io.File
import java.lang.ref.WeakReference
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Activity recreation and simultaneous views share a source's single live operation. */
internal class ForwardQueueModel : ViewModel() {
    data class Target(val id: Long, val title: String)
    data class Snapshot(
        val chats: List<Target> = emptyList(),
        val rows: List<Long> = emptyList(),
        val fromSelection: Boolean = false,
        val results: List<ForwardResult>? = null,
        val storageFailed: Boolean = false,
    )

    private lateinit var session: Session
    val state get() = session.state

    fun connect(context: Context, repo: Repo, source: Long) {
        val shared = synchronized(sessions) {
            sessions.entries.removeAll { it.value.get() == null }
            sessions[source]?.get() ?: Session(context.applicationContext, repo, source).also {
                sessions[source] = WeakReference(it)
            }
        }
        session = shared
        shared.restore()
    }

    fun start(rows: List<MessageRow>, chats: List<ConversationEntity>, fromSelection: Boolean) =
        session.start(rows, chats, fromSelection)

    fun retryRejected() = session.retry()
    fun finish() = session.finish()

    private class Session(val context: Context, val repo: Repo, val sourceId: Long) {
        private val ledger = synchronized(sessions) {
            sharedLedger ?: ForwardLedger(context).also { sharedLedger = it }
        }
        private val serial = Mutex()
        private val _state = MutableStateFlow<Snapshot?>(null)
        val state = _state.asStateFlow()

        fun restore() = work {
            if (_state.value == null) {
                val batch = loadCurrent()
                _state.value = batch?.let { report(it) }
            }
        }

        fun start(rows: List<MessageRow>, targets: List<ConversationEntity>, fromSelection: Boolean) = work {
            val existing = loadCurrent()
            if (existing != null) {
                _state.value = report(existing)
                return@work
            }
            val source = repo.db.conversations().byId(sourceId)
                ?: return@work
            val sources = rows.distinctBy { it.msg.id }.filter { it.msg.convoId == sourceId }
            val destinations = targets.distinctBy { it.id }
            if (sources.isEmpty() || destinations.isEmpty() ||
                sources.size.toLong() * destinations.size > 2000) return@work
            val capturedSources = sources.associate { it.msg.id to sourceHash(it.msg, it.parts) }
            val batch = ForwardLedger.Batch(UUID.randomUUID().toString(), sourceId, source.sourceIdentity(),
                destinations.flatMap { target ->
                    sources.map { row -> ForwardLedger.Entry(
                        ForwardJob(target.id, row.msg.id), capturedSources.getValue(row.msg.id), target.identity()) }
                })
            ledger.create(batch) // no outbound call until this transaction succeeds
            run(batch, fromSelection)
        }

        fun retry() = work {
            val batch = loadCurrent() ?: return@work
            if (batch.entries.any { it.state.mayRetry }) run(batch, false)
        }

        fun finish() = work {
            // Dismiss the shown report, not a concurrent forward in progress.
            if (_state.value?.results != null || _state.value?.storageFailed == true) {
                if (_state.value?.storageFailed != true) loadCurrent()?.let { ledger.dismiss(it) }
                _state.value = null
            }
        }

        private fun work(block: suspend () -> Unit) {
            repo.scope.launch {
                serial.withLock {
                    try { block() }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        // Report nothing contradictory if the ledger is unavailable. New
                        // requests still have to open it successfully before sending.
                        _state.value = Snapshot(storageFailed = true)
                    }
                }
            }
        }

        private suspend fun loadCurrent(): ForwardLedger.Batch? {
            val batch = ledger.load(sourceId) ?: return null
            val source = repo.db.conversations().byId(sourceId)
            if (source?.sourceIdentity() != batch.sourceHash) {
                // A rebuilt Room database can reuse the numeric source id.
                ledger.dismiss(batch)
                return null
            }
            return batch
        }

        private suspend fun report(batch: ForwardLedger.Batch, fromSelection: Boolean = false): Snapshot {
            val targets = batch.entries.distinctBy { it.job.chatId }.map { entry ->
                val c = repo.db.conversations().byId(entry.job.chatId)
                Target(entry.job.chatId, c?.takeIf { !it.hidden && it.identity() == entry.targetHash }
                    ?.displayTitle()?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.forward_destination_unavailable))
            }
            return Snapshot(targets, batch.entries.map { it.job.messageId }.distinct(), fromSelection,
                batch.entries.map { it.state.result(it.job, it.acceptedId) })
        }

        private suspend fun run(batch: ForwardLedger.Batch, fromSelection: Boolean) {
            _state.value = Snapshot(fromSelection = fromSelection)
            for ((i, entry) in batch.entries.filter { it.state.mayRetry }.withIndex()) {
                if (i > 0) delay(ThreadActivity.FORWARD_GAP_MS)
                if (repo.db.conversations().byId(sourceId)?.sourceIdentity() != batch.sourceHash) break
                ledger.record(batch, entry, enqueue(batch, entry))
            }
            _state.value = loadCurrent()?.let { report(it, fromSelection) }
        }

        private suspend fun enqueue(batch: ForwardLedger.Batch, entry: ForwardLedger.Entry): ForwardResult {
            val job = entry.job
            val unavailable = ForwardResult.rejected(job, ForwardRejection.UNAVAILABLE)
            val current = repo.db.messages().visibleById(sourceId, job.messageId)
            if (current == null || current.mmsIncomplete || current.deletedAt != null || current.blockedByKeyword ||
                current.convoId != sourceId) return unavailable
            val dest = repo.db.conversations().byId(job.chatId)
            if (dest == null || dest.hidden || dest.identity() != entry.targetHash) return unavailable
            val parts = repo.db.parts().visibleByMessages(listOf(current.id))
            if (sourceHash(current, parts) != entry.sourceHash ||
                (parts.isEmpty() && com.shomer.messages.data.MmsStub.isStub(current.body))) return unavailable
            val staged = try {
                stageForwardParts(context, repo, parts)
            } catch (e: CancellationException) {
                throw e
            } catch (_: ForwardAttachmentLimit) {
                return ForwardResult.rejected(job, ForwardRejection.ATTACHMENT_LIMIT)
            } catch (_: Exception) {
                return unavailable
            }
            // Arm immediately before the outbox insert. An interruption during
            // validation/copy is still provably unsubmitted and may be retried.
            val evidence = ForwardWriteEvidence(
                durableArm = { check(ledger.arm(batch, entry)) },
                durableAcceptance = { id -> ledger.record(batch, entry, ForwardResult(job, id)) },
            )
            var retain = false
            try {
                // Recheck again after a potentially slow attachment copy.
                val fresh = repo.db.messages().visibleById(sourceId, current.id)
                if (fresh == null || fresh.deletedAt != null || fresh.blockedByKeyword ||
                    sourceHash(fresh, repo.db.parts().visibleByMessages(listOf(fresh.id))) != entry.sourceHash)
                    return unavailable
                val id = repo.queueForward(dest, fresh.body, staged, evidence)
                retain = id != null
                return if (id != null) ForwardResult(job, id)
                    else ForwardResult.rejected(job, ForwardRejection.NOT_QUEUED)
            } catch (e: CancellationException) {
                retain = evidence.started
                throw e
            } catch (_: Exception) {
                val id = evidence.acceptedId
                retain = evidence.started
                return when {
                    id != null -> ForwardResult(job, id)
                    evidence.started -> ForwardResult.rejected(job, ForwardRejection.QUEUE_UNKNOWN)
                    else -> ForwardResult.rejected(job, ForwardRejection.NOT_QUEUED)
                }
            } finally {
                if (!retain) discardForwardParts(staged)
            }
        }
    }

    companion object {
        private val sessions = mutableMapOf<Long, WeakReference<Session>>()
        private var sharedLedger: ForwardLedger? = null
    }
}

// Source outcomes remain visible even when its group sending mode changes.
private fun ConversationEntity.sourceIdentity() = forwardFingerprint(convoKey)
private fun ConversationEntity.identity() = forwardFingerprint(convoKey, addresses, groupMode.toString())
private fun sourceHash(row: MessageEntity, parts: List<PartEntity>): String {
    val fields = mutableListOf(row.id.toString(), row.convoId.toString(), row.address, row.body,
        row.date.toString(), row.isMine.toString(), row.isMms.toString())
    for (p in parts.sortedBy { it.id }) {
        fields.addAll(listOf(p.id.toString(), p.mimeType, p.fileName, p.filePath, p.size.toString()))
    }
    return forwardFingerprint(*fields.toTypedArray())
}

internal class ForwardAttachmentLimit : java.io.IOException()

/** Forward owns a unique complete copy, or fails without sending a text-only
 *  substitute. Use the recovery-aware repository stream even when cache is gone. */
internal suspend fun stageForwardParts(context: Context, repo: Repo,
                                      parts: List<com.shomer.messages.data.PartEntity>):
    List<Triple<String, String, String>> {
    val dir = File(context.filesDir, "parts").apply { mkdirs() }
    val copies = mutableListOf<Triple<String, String, String>>()
    var complete = false
    try {
        if (parts.size > com.shomer.messages.util.AttachLimits.MAX_ITEMS) throw ForwardAttachmentLimit()
        for (part in parts) {
            val copy = File.createTempFile("fwd_", ".part", dir)
            try {
                val size = copy.outputStream().use { repo.writeCompleteAttachment(part, it) }
                if (!com.shomer.messages.util.AttachLimits.fits(context, copies, part.mimeType, size))
                    throw ForwardAttachmentLimit()
                copies.add(Triple(copy.absolutePath, part.mimeType, part.fileName))
            } catch (e: Throwable) {
                copy.delete()
                throw e
            }
        }
        complete = true
        return copies
    } finally {
        if (!complete) discardForwardParts(copies)
    }
}

internal fun discardForwardParts(parts: List<Triple<String, String, String>>) {
    parts.forEach { (path, _, _) -> runCatching { File(path).delete() } }
}
