package com.shomer.messages.ui

import kotlinx.coroutines.CancellationException

/** One source message to one destination chat is one queue operation. */
internal data class ForwardJob(val chatId: Long, val messageId: Long)
internal enum class ForwardRejection { UNAVAILABLE, ATTACHMENT_LIMIT, NOT_QUEUED, QUEUE_UNKNOWN }

internal data class ForwardResult(
    val job: ForwardJob,
    val queuedId: Long?,
    val rejection: ForwardRejection? = null,
) {
    val mayRetry: Boolean get() = queuedId == null && rejection != ForwardRejection.QUEUE_UNKNOWN

    companion object {
        fun rejected(job: ForwardJob, reason: ForwardRejection) = ForwardResult(job, null, reason)
    }
}

/** Only locally rejected items are eligible. A carrier failure belongs to the
 *  existing outbox message and must never enqueue a second copy here. */
internal class ForwardBatch(jobs: List<ForwardJob>) {
    val jobs: List<ForwardJob> = jobs.distinct()
    private val results = mutableMapOf<ForwardJob, ForwardResult>()

    suspend fun run(waitBetween: suspend () -> Unit, enqueue: suspend (ForwardJob) -> ForwardResult): List<ForwardResult> {
        val pending = jobs.filter { results[it]?.mayRetry != false }
        for ((i, job) in pending.withIndex()) {
            if (i > 0) waitBetween()
            val result = try {
                enqueue(job)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ForwardResult.rejected(job, ForwardRejection.NOT_QUEUED)
            }
            results[job] = result
        }
        return jobs.map { results.getValue(it) }
    }
}

/** Durable semantics; the sidecar never guesses whether an armed send was accepted. */
internal enum class ForwardJournalState(val mayRetry: Boolean) {
    NEW(true), ARMED(false), ACCEPTED(false), UNAVAILABLE(true), ATTACHMENT_LIMIT(true),
    REJECTED(true), UNKNOWN(false);

    fun result(job: ForwardJob, acceptedId: Long?): ForwardResult = when (this) {
        NEW -> ForwardResult.rejected(job, ForwardRejection.NOT_QUEUED)
        ARMED, UNKNOWN -> ForwardResult.rejected(job, ForwardRejection.QUEUE_UNKNOWN)
        ACCEPTED -> acceptedId?.takeIf { it > 0 }?.let { ForwardResult(job, it) }
            ?: ForwardResult.rejected(job, ForwardRejection.QUEUE_UNKNOWN)
        UNAVAILABLE -> ForwardResult.rejected(job, ForwardRejection.UNAVAILABLE)
        ATTACHMENT_LIMIT -> ForwardResult.rejected(job, ForwardRejection.ATTACHMENT_LIMIT)
        REJECTED -> ForwardResult.rejected(job, ForwardRejection.NOT_QUEUED)
    }
}

/** Length-prefix fields so arbitrary app text cannot alias another identity. */
internal fun forwardFingerprint(vararg fields: String): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    for (s in fields) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        val size = bytes.size
        for (shift in listOf(24, 16, 8, 0)) digest.update((size ushr shift).toByte())
        digest.update(bytes)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
