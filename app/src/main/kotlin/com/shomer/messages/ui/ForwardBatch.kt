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
