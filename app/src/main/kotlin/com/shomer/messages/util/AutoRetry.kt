package com.shomer.messages.util

import android.content.Context
import android.telephony.PhoneStateListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import android.telephony.ServiceState
import android.telephony.TelephonyManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.shomer.messages.data.MsgStatus
import com.shomer.messages.sms.Sender

/**
 * "Retry when service is available" for failed sends.
 *
 * Message ids are parked in prefs; a service-state listener (voice service,
 * not data — flip phones often have no data plan) plus an app-resume sweep
 * fire the retries. Ids are removed once retried or once the message is no
 * longer FAILED (sent some other way, deleted, and so on).
 */
object AutoRetry {

    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableMapOf<Int, Pair<TelephonyManager, PhoneStateListener>>()
    private val sweeping = kotlinx.coroutines.sync.Mutex()

    fun pending(context: Context): Set<Long> =
        Prefs.get(context).autoRetryIds.mapNotNull { it.toLongOrNull() }.toSet()

    fun add(context: Context, messageId: Long) {
        val p = Prefs.get(context)
        synchronized(this) { p.autoRetryIds = p.autoRetryIds + messageId.toString() }
        val repo = com.shomer.messages.data.Repo.get(context)
        repo.scope.launch(Dispatchers.IO) {
            if (!repo.armAutomaticRetry(messageId)) {
                val m = repo.db.messages().byId(messageId)
                if (m?.status != MsgStatus.RETRYING) {
                    remove(context, messageId)
                    val reason = if (Sender.hasOutgoingRole(context))
                        com.shomer.messages.R.string.send_original_sms_sim_unavailable
                    else com.shomer.messages.R.string.send_requires_sms_role
                    main.post {
                        com.shomer.messages.ui.DsmsToast.makeText(
                            context, reason, android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            sweep(context.applicationContext)
        }
    }

    @Synchronized
    private fun remove(context: Context, messageId: Long) {
        val p = Prefs.get(context)
        p.autoRetryIds = p.autoRetryIds - messageId.toString()
    }

    /** Sweep uses the parked message's own line; another SIM's service is irrelevant. */
    fun sweep(context: Context) {
        val app = context.applicationContext
        register(app)
        if (!Sender.hasOutgoingRole(app)) return
        val repo = com.shomer.messages.data.Repo.get(app)
        repo.scope.launch(Dispatchers.IO) {
            if (!sweeping.tryLock()) return@launch
            try {
                for (id in pending(app)) {
                    val m = repo.db.messages().byId(id)
                    val st = m?.status
                    if (m == null || (st != MsgStatus.FAILED && st != MsgStatus.RETRYING)) {
                        remove(app, id)
                        continue
                    }
                    try {
                        if (repo.retry(id, automatic = true)) {
                            DiagLog.log(app, "sms-send", "auto-retry claimed msg=$id")
                            remove(app, id)
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                      catch (_: Exception) {}
                }
            } finally {
                sweeping.unlock()
                if (pending(app).isEmpty()) register(app)
            }
        }
    }

    /** Android callbacks require a Looper on the registering thread. Watch each
     * active subscription so a non-default line can recover without restarting. */
    fun register(context: Context) {
        val app = context.applicationContext
        main.post {
            val wanted = if (pending(app).isEmpty() || !Sender.hasOutgoingRole(app)) emptySet()
                         else Sender.watchableSubscriptions(app)
            for (old in listeners.keys.toList()) if (old !in wanted) {
                listeners.remove(old)?.let { (manager, listener) ->
                    @Suppress("DEPRECATION")
                    runCatching { manager.listen(listener, PhoneStateListener.LISTEN_NONE) }
                }
            }
            val base = app.getSystemService(TelephonyManager::class.java) ?: return@post
            for (id in wanted - listeners.keys) {
                runCatching {
                    val manager = if (Build.VERSION.SDK_INT >= 24 && id >= 0) base.createForSubscriptionId(id) else base
                    val listener = object : PhoneStateListener() {
                        @Deprecated("Deprecated in Java")
                        override fun onServiceStateChanged(state: ServiceState?) {
                            if (state?.state == ServiceState.STATE_IN_SERVICE) sweep(app)
                        }
                    }
                    @Suppress("DEPRECATION")
                    manager.listen(listener, PhoneStateListener.LISTEN_SERVICE_STATE)
                    listeners[id] = manager to listener
                }
            }
        }
    }
}
