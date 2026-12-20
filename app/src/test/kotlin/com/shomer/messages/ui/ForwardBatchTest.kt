package com.shomer.messages.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ForwardBatchTest {
    @Test fun partialBatchContinuesAcrossErrorsAndRetryNeverRequeuesAcceptedPairs() = runBlocking {
        val targets = listOf(ForwardJob(1, 10), ForwardJob(1, 11), ForwardJob(2, 10), ForwardJob(2, 11))
        val batch = ForwardBatch(targets + targets.first())
        val visited = mutableListOf<ForwardJob>()
        var pauses = 0
        val initial = batch.run({ pauses++ }) { job ->
            visited += job
            when (job) {
                targets[1] -> error("I/O failed before queue write")
                targets[2] -> ForwardResult.rejected(job, ForwardRejection.UNAVAILABLE)
                else -> ForwardResult(job, job.chatId * 100 + job.messageId)
            }
        }
        assertEquals(targets, visited)
        assertEquals(3, pauses)
        assertEquals(listOf(110L, null, null, 211L), initial.map { it.queuedId })
        assertEquals(listOf(null, ForwardRejection.NOT_QUEUED, ForwardRejection.UNAVAILABLE, null),
            initial.map { it.rejection })
        visited.clear()
        val retried = batch.run({ pauses++ }) { job ->
            visited += job
            ForwardResult(job, 900 + job.messageId)
        }
        assertEquals(listOf(targets[1], targets[2]), visited)
        assertEquals(4, pauses)
        assertEquals(listOf(110L, 911L, 910L, 211L), retried.map { it.queuedId })
        visited.clear()
        assertEquals(retried, batch.run({ error("No pending work") }) {
            visited += it
            error("Already accepted")
        })
        assertTrue(visited.isEmpty())
    }

    @Test fun unknownQueueAcceptanceIsNeverAutomaticallyRetried() = runBlocking {
        val uncertain = ForwardJob(1, 1)
        val rejected = ForwardJob(1, 2)
        val batch = ForwardBatch(listOf(uncertain, rejected))
        val initial = batch.run({}) {
            ForwardResult.rejected(it, if (it == uncertain) ForwardRejection.QUEUE_UNKNOWN else ForwardRejection.NOT_QUEUED)
        }
        assertEquals(listOf(false, true), initial.map { it.mayRetry })
        val later = batch.run({}) {
            assertEquals(rejected, it)
            ForwardResult(it, 100L)
        }
        assertEquals(ForwardRejection.QUEUE_UNKNOWN, later[0].rejection)
        assertEquals(100L, later[1].queuedId)
    }

    @Test fun cancellationIsNeverReportedAsALocalRejection() = runBlocking {
        val batch = ForwardBatch(listOf(ForwardJob(1, 10)))
        val canceled = try {
            batch.run({}) { throw CancellationException("Canceled") }
            false
        } catch (_: CancellationException) {
            true
        }
        assertTrue(canceled)
    }
}
