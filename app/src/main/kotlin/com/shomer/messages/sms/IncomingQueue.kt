package com.shomer.messages.sms

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.provider.Telephony
import com.shomer.messages.data.IncomingEvent
import com.shomer.messages.data.Repo
import com.shomer.messages.notify.NotificationHelper
import com.shomer.messages.util.DiagLog
import com.shomer.messages.util.UserStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Durable short broadcast admission; independently bounded SMS, push and callback lanes.
 * Live arrival authority is process-local only and is consumed before processing a row. */
internal object IncomingQueue {
    const val SMS = 1
    const val WAP = 2
    const val RESULT = 3
    const val TRANSFER = 4
    const val NOTICE = 5
    private const val JOB_ID = 0x4d53494e
    private const val DUE_JOB_ID = 0x4d53494f
    private const val BATCH = 24
    private val live = ConcurrentHashMap<Long, Long>()
    private val gates = Array(5) { Mutex() }
    private val signals = Array(5) { Channel<Unit>(Channel.CONFLATED) }
    private var started = false

    fun ownsRole(c: Context) = UserStorage.isUnlocked(c) && runCatching {
        Telephony.Sms.getDefaultSmsPackage(c) == c.packageName
    }.getOrDefault(false)

    fun eventKey(digest: String?) = digest?.let { "sms:$it" } ?: UUID.randomUUID().toString()

    internal suspend fun admitEvent(db: com.shomer.messages.data.AppDb, row: IncomingEvent): Long =
        db.incomingEvents().admit(row)

    @Synchronized private fun arm(c: Context) {
        val scheduler = c.getSystemService(JobScheduler::class.java) ?: return
        runCatching {
            val pendingIds = scheduler.allPendingJobs.map { it.id }.toSet()
            if (JOB_ID !in pendingIds) {
                val job = JobInfo.Builder(JOB_ID, ComponentName(c, IncomingQueueJob::class.java))
                    .setPeriodic(15 * 60_000L).setPersisted(true).build()
                if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS)
                    DiagLog.log(c, "incoming-queue", "persistent wake unavailable")
            }
            if (DUE_JOB_ID !in pendingIds) {
                val due = JobInfo.Builder(DUE_JOB_ID, ComponentName(c, IncomingQueueJob::class.java))
                    .setMinimumLatency(1_000L).setOverrideDeadline(15_000L).setPersisted(true).build()
                if (scheduler.schedule(due) != JobScheduler.RESULT_SUCCESS)
                    DiagLog.log(c, "incoming-queue", "near-term wake deferred")
            }
        }
    }

    private val admissionGate = Mutex()

    suspend fun admit(c: Context, row: IncomingEvent, liveAt: Long? = null): Long = admissionGate.withLock {
        // Arm before committing so a process death immediately after admission
        // cannot leave an event with no durable wake. No IP network constraint:
        // carrier SMS/MMS may be available without ordinary Internet.
        arm(c)
        val repo = Repo.get(c)
        val id = admitEvent(repo.db, row)
        if (id > 0 && liveAt != null) live[id] = liveAt
        kick(c)
        id
    }

    /** Notice is inserted in the message transaction before calling this.
     * On process death before this wake, the already-armed periodic job or
     * startup recovery will post it quietly, never replay auto-reply. */
    fun wakeNotice(c: Context, id: Long, liveAt: Long?) {
        if (id > 0 && liveAt != null) live[id] = liveAt
        arm(c)
        kick(c)
    }

    @Synchronized fun kick(context: Context) {
        val c = context.applicationContext
        if (!ownsRole(c)) return
        val repo = Repo.get(c)
        if (!started) {
            started = true
            for (i in signals.indices) repo.scope.launch {
                for (ignored in signals[i]) {
                    try {
                        drain(c, i + 1)
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) {
                        DiagLog.log(c, "incoming-queue", "lane deferred")
                    }
                }
            }
        }
        for (signal in signals) signal.trySend(Unit)
    }

    suspend fun drain(c: Context, kind: Int) = gates[kind - 1].withLock {
        if (!ownsRole(c)) return@withLock
        val repo = Repo.get(c)
        val dao = repo.db.incomingEvents()
        val rows = admissionGate.withLock {
            dao.due(kind, System.currentTimeMillis(), if (kind == WAP) 4 else BATCH)
        }
        if (kind == NOTICE) {
            drainNotices(c, rows)
        } else for (row in rows) {
            if (!ownsRole(c)) break
            val at = live.remove(row.id)
            try {
                when (kind) {
                    SMS -> {
                        repo.receiveQueuedSms(row, at)
                    }
                    WAP -> MmsPushReceiver().handle(c, row.payload ?: ByteArray(0), row.subId)
                    RESULT -> MmsPushReceiver.completeQueuedResult(c, row, at)
                    TRANSFER -> if (!MmsPushReceiver.processQueuedTransfer(c, row)) {
                        dao.postpone(row.id, System.currentTimeMillis() + 15_000L)
                        continue
                    }
                }
                dao.remove(row.id)
                if (kind == RESULT) {
                    dao.wakeKind(TRANSFER)
                    kick(c)
                    repo.syncRecentFromTelephony()
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                // Keep the exact event. No infinite immediate retry and no
                // dropping accepted messages because a queue is large.
                dao.postpone(row.id, System.currentTimeMillis() + 15_000L)
            }
        }
        if (rows.size == (if (kind == WAP) 4 else BATCH)) signals[kind - 1].trySend(Unit)
        else if (dao.countKind(kind) != 0) {
            // One coalesced wake per lane. No per-event timer chain.
            scheduleNext(c, kind)
        }
        admissionGate.withLock {
            if (dao.count() == 0) c.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
        }
    }

    private suspend fun drainNotices(c: Context, rows: List<IncomingEvent>) {
        val repo = Repo.get(c)
        val dao = repo.db.incomingEvents()
        // Group only eligible current rows, not an old body or cached sender.
        val groups = LinkedHashMap<Long, MutableList<Pair<IncomingEvent, com.shomer.messages.data.MessageEntity>>>()
        val single = com.shomer.messages.util.Prefs.get(c).notifMode != "per_convo"
        for (row in rows) {
            val msg = row.providerId?.let { repo.db.messages().byId(it) }
            val convo = msg?.let { repo.db.conversations().byId(it.convoId) }
            val visible = if (msg != null && convo != null)
                repo.db.messages().visibleById(convo.id, msg.id) else null
            if (msg == null || convo == null || visible == null || visible.read ||
                visible.deletedAt != null || visible.blockedByKeyword || convo.hidden || convo.notifBlocked ||
                (convo.filtered && !(convo.walled && visible.filterCode.isNotEmpty()))) {
                live.remove(row.id)
                dao.remove(row.id)
                continue
            }
            groups.getOrPut(if (single) 0L else convo.id) { ArrayList() }.add(row to visible)
        }
        for (group in groups.values) {
            val latest = group.maxWithOrNull(compareBy({ it.second.date }, { it.second.id })) ?: continue
            var shouldAlert = false
            for ((row, _) in group) {
                if (live.remove(row.id) != null && !row.providerStarted) shouldAlert = true
                dao.beginProvider(row.id)
            }
            try {
                val convo = repo.db.conversations().byId(latest.second.convoId)
                if (convo != null) NotificationHelper.notifyMessage(c, convo, latest.second, quiet = !shouldAlert)
                for ((row, _) in group) dao.remove(row.id)
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                for ((row, _) in group) dao.postpone(row.id, System.currentTimeMillis() + 15_000L)
            }
        }
    }

    private val nextWake = arrayOfNulls<Job>(5)
    @Synchronized private fun scheduleNext(c: Context, kind: Int) {
        val i = kind - 1
        if (nextWake[i]?.isActive == true) return
        nextWake[i] = Repo.get(c).scope.launch {
            delay(15_100L)
            synchronized(this@IncomingQueue) { nextWake[i] = null }
            signals[i].trySend(Unit)
        }
    }

    suspend fun recover(c: Context) {
        if (!ownsRole(c)) return
        kick(c)
        // Job and process lanes use the very same gate and entry points.
        // A stopped job cannot leave another unbounded drain behind.
        kotlinx.coroutines.coroutineScope {
            for (kind in SMS..NOTICE) launch { drain(c, kind) }
        }
    }
}

class IncomingQueueJob : JobService() {
    private val running = ConcurrentHashMap<Int, Job>()
    override fun onStartJob(params: JobParameters): Boolean {
        if (!IncomingQueue.ownsRole(this)) return false
        val work = Repo.get(this).scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try { IncomingQueue.recover(applicationContext) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { }
            finally {
                val current = kotlinx.coroutines.currentCoroutineContext()[Job]
                if (current != null && running.remove(params.jobId, current))
                    jobFinished(params, false)
            }
        }
        running.put(params.jobId, work)?.cancel()
        work.start()
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        return true
    }
}
