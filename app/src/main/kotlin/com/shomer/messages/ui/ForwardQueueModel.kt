package com.shomer.messages.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import com.shomer.messages.data.ConversationEntity
import com.shomer.messages.data.ForwardWriteEvidence
import com.shomer.messages.data.Repo
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Keep the same results and retry set on a configuration change. The actual
 *  work follows the app's durable outgoing queue, not the Activity lifetime. */
internal class ForwardQueueModel : ViewModel() {
    data class Snapshot(
        val chats: List<ConversationEntity>,
        val rows: List<MessageRow>,
        val fromSelection: Boolean,
        val results: List<ForwardResult>? = null,
    )

    private class Operation(
        val context: Context,
        val repo: Repo,
        val snapshot: Snapshot,
        val batch: ForwardBatch,
    )

    private var operation: Operation? = null
    private val _state = MutableStateFlow<Snapshot?>(null)
    val state = _state.asStateFlow()

    fun start(context: Context, repo: Repo, rows: List<MessageRow>, chats: List<ConversationEntity>,
              fromSelection: Boolean) {
        if (operation != null || rows.isEmpty() || chats.isEmpty()) return
        val snap = Snapshot(chats.distinctBy { it.id }, rows.distinctBy { it.msg.id }, fromSelection)
        val jobs = snap.chats.flatMap { chat -> snap.rows.map { ForwardJob(chat.id, it.msg.id) } }
        val op = Operation(context.applicationContext, repo, snap, ForwardBatch(jobs))
        operation = op
        run(op)
    }

    fun retryRejected() {
        val op = operation ?: return
        if (_state.value?.results?.any { it.mayRetry } != true) return
        run(op)
    }

    fun finish() {
        if (_state.value?.results == null) return
        operation = null
        _state.value = null
    }

    private fun run(op: Operation) {
        _state.value = op.snapshot
        op.repo.scope.launch {
            val rows = op.snapshot.rows.associateBy { it.msg.id }
            val targets = op.snapshot.chats.associateBy { it.id }
            val result = op.batch.run({ delay(ThreadActivity.FORWARD_GAP_MS) }) enqueue@ { job ->
                val selected = rows.getValue(job.messageId)
                val unavailable = ForwardResult.rejected(job, ForwardRejection.UNAVAILABLE)
                val current = op.repo.db.messages().byId(job.messageId)
                if (current == null || current.deletedAt != null || current.blockedByKeyword ||
                    current.convoId != selected.msg.convoId || current.body != selected.msg.body) return@enqueue unavailable
                val dest = op.repo.db.conversations().byId(job.chatId)
                if (dest == null || dest.hidden) return@enqueue unavailable
                val storedParts = op.repo.db.parts().byMessage(current.id)
                if (selected.parts.any { expected -> storedParts.none { it.id == expected.id } } ||
                    (storedParts.isEmpty() && com.shomer.messages.data.MmsStub.isStub(current.body)))
                    return@enqueue unavailable
                val staged = try {
                    stageForwardParts(op.context, op.repo, storedParts)
                } catch (_: ForwardAttachmentLimit) {
                    return@enqueue ForwardResult.rejected(job, ForwardRejection.ATTACHMENT_LIMIT)
                } catch (_: com.shomer.messages.data.MissingMessageAttachment) {
                    return@enqueue unavailable
                }
                val evidence = ForwardWriteEvidence()
                var retain = false
                try {
                    val id = op.repo.queueForward(targets.getValue(job.chatId), current.body, staged, evidence)
                    retain = id != null
                    if (id != null) ForwardResult(job, id)
                    else ForwardResult.rejected(job, ForwardRejection.NOT_QUEUED)
                } catch (e: CancellationException) {
                    retain = evidence.started
                    throw e
                } catch (_: Exception) {
                    val id = evidence.acceptedId
                    retain = evidence.started
                    when {
                        id != null -> ForwardResult(job, id)
                        evidence.started -> ForwardResult.rejected(job, ForwardRejection.QUEUE_UNKNOWN)
                        else -> ForwardResult.rejected(job, ForwardRejection.NOT_QUEUED)
                    }
                } finally {
                    if (!retain) discardForwardParts(staged)
                }
            }
            _state.value = op.snapshot.copy(results = result)
        }
    }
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
