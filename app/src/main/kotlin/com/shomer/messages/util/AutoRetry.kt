package com.shomer.messages.util

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telephony.PhoneStateListener
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.widget.Toast
import com.shomer.messages.R
import com.shomer.messages.data.MsgStatus
import com.shomer.messages.data.Repo
import com.shomer.messages.sms.Sender
import com.shomer.messages.ui.DsmsToast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Only a durable, explicitly armed Room row is permission to retry. */
object AutoRetry {
    private const val JOB_ID = 0x534d5352
    private const val CHECK_INTERVAL_MS = 15 * 60 * 1000L
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableMapOf<Int, Pair<TelephonyManager, PhoneStateListener>>()
    private var subscriptions: Pair<SubscriptionManager, SubscriptionManager.OnSubscriptionsChangedListener>? = null
    private val sweeping = Mutex()
    // A newly registered listener may synchronously report its current state.
    // Coalesce bursts before issuing a new, serialized Room sweep.
    private var pendingSweep: Runnable? = null

    fun unavailableReason(context: Context, subId: Int): Int? = when {
        Build.VERSION.SDK_INT < 26 -> R.string.auto_retry_platform_unavailable
        !Sender.hasOutgoingRole(context) -> R.string.send_requires_sms_role
        !Sender.canUseSubscription(context, subId) -> R.string.send_original_sms_sim_unavailable
        else -> null
    }

    fun add(context: Context, messageId: Long) {
        val app = context.applicationContext
        if (!UserStorage.isUnlocked(app)) return
        val repo = Repo.get(app)
        repo.scope.launch(Dispatchers.IO) {
            val m = repo.db.messages().byId(messageId)
            val reason = if (m == null) R.string.auto_retry_not_armed else unavailableReason(app, m.subId)
            val feedback = when {
                reason != null -> reason
                else -> sweeping.withLock {
                    // Register first so a process killed just after committing the armed row
                    // still has a future check. A check with no armed rows just cancels itself.
                    val backgroundAvailable = updateFallbackJob(app, wanted = true)
                    if (repo.armAutomaticRetry(messageId) ||
                        repo.db.messages().byId(messageId)?.status == MsgStatus.RETRYING
                    ) {
                        if (backgroundAvailable) R.string.retry_on_service_armed
                        else R.string.auto_retry_background_unavailable
                    } else R.string.auto_retry_not_armed
                }
            }
            main.post { DsmsToast.makeText(app, feedback, Toast.LENGTH_SHORT).show() }
            sweep(app)
        }
    }

    /** Called by process startup, boot/unlock, inbox resume and telephony listeners. */
    fun sweep(context: Context) {
        val app = context.applicationContext
        main.post {
            pendingSweep?.let(main::removeCallbacks)
            val run = Runnable {
                pendingSweep = null
                if (UserStorage.isUnlocked(app)) {
                    Repo.get(app).scope.launch(Dispatchers.IO) {
                        runCatching { sweepNow(app) }
                            .onFailure { if (it is CancellationException) throw it }
                    }
                }
            }
            pendingSweep = run
            main.postDelayed(run, 150L)
        }
    }

    internal suspend fun sweepNow(app: Context) {
        if (!UserStorage.isUnlocked(app)) return
        sweeping.withLock {
            val repo = Repo.get(app)
            val dao = repo.db.messages()
            val ids = dao.pendingAutomaticRetryIds()
            updateWatchers(app, ids.isNotEmpty())
            if (Build.VERSION.SDK_INT < 26 || !Sender.hasOutgoingRole(app)) return@withLock

            for (id in ids) {
                currentCoroutineContext().ensureActive()
                try {
                    // If JobScheduler stops the sweep, complete the current DB claim + dispatch
                    // invocation but don't claim another row after cancellation.
                    withContext(NonCancellable) {
                        if (repo.retry(id, automatic = true)) {
                            DiagLog.log(app, "sms-send", "auto-retry claimed msg=$id")
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Keep unclaimed jobs parked; recover after another service observation.
                }
            }
            currentCoroutineContext().ensureActive()
            if (dao.pendingAutomaticRetryIds().isEmpty()) updateWatchers(app, false)
        }
    }

    private fun updateWatchers(app: Context, pending: Boolean) {
        updateFallbackJob(app, pending && Build.VERSION.SDK_INT >= 26)
        main.post { updatePhoneListeners(app, pending) }
    }

    private fun updateFallbackJob(app: Context, wanted: Boolean): Boolean {
        val scheduler = app.getSystemService(JobScheduler::class.java) ?: return false
        val ok = runCatching {
            val registered = scheduler.allPendingJobs.any { it.id == JOB_ID }
            if (!wanted && registered) scheduler.cancel(JOB_ID)
            if (wanted && !registered) {
                // Voice/SMS service needn't have data; don't require an IP network.
                // Android can defer this in Doze. BootReceiver re-arms after unlock.
                val job = JobInfo.Builder(JOB_ID, ComponentName(app, AutoRetryJob::class.java))
                    .setPeriodic(CHECK_INTERVAL_MS)
                    .setPersisted(true)
                    .build()
                scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
            } else true
        }.getOrDefault(false)
        if (!ok) DiagLog.log(app, "sms-send", "auto-retry background check unavailable")
        return ok
    }

    @Suppress("DEPRECATION", "MissingPermission")
    private fun updatePhoneListeners(app: Context, pending: Boolean) {
        val shouldWatch = pending && Build.VERSION.SDK_INT >= 26 && Sender.hasOutgoingRole(app)
        val wanted = if (shouldWatch) Sender.watchableSubscriptions(app) else emptySet()
        for (old in listeners.keys.toList()) if (old !in wanted) {
            listeners.remove(old)?.let { (manager, listener) ->
                runCatching { manager.listen(listener, PhoneStateListener.LISTEN_NONE) }
            }
        }
        if (shouldWatch && subscriptions == null) runCatching {
            val manager = app.getSystemService(SubscriptionManager::class.java) ?: return@runCatching
            val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
                override fun onSubscriptionsChanged() = sweep(app)
            }
            manager.addOnSubscriptionsChangedListener(listener)
            subscriptions = manager to listener
        } else if (!shouldWatch) {
            subscriptions?.let { (manager, listener) ->
                runCatching { manager.removeOnSubscriptionsChangedListener(listener) }
            }
            subscriptions = null
        }
        val base = app.getSystemService(TelephonyManager::class.java) ?: return
        for (id in wanted - listeners.keys) runCatching {
            val manager = if (Build.VERSION.SDK_INT >= 24) base.createForSubscriptionId(id) else return@runCatching
            val listener = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onServiceStateChanged(state: ServiceState?) {
                    if (state?.state == ServiceState.STATE_IN_SERVICE) sweep(app)
                }
            }
            manager.listen(listener, PhoneStateListener.LISTEN_SERVICE_STATE)
            listeners[id] = manager to listener
        }
    }
}

/** A background check when the service listener's process has died. */
class AutoRetryJob : JobService() {
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (!UserStorage.isUnlocked(this)) return false
        val app = applicationContext
        running = Repo.get(app).scope.launch(Dispatchers.Main) {
            try {
                withContext(Dispatchers.IO) { AutoRetry.sweepNow(app) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The periodic check remains registered.
            }
            running = null
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        running = null
        // Regular periodic scheduling is sufficient; no immediate failure loop.
        return false
    }
}
