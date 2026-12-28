package com.shomer.messages.sms

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import com.shomer.messages.data.AutoReplyTicket
import com.shomer.messages.data.Repo
import com.shomer.messages.util.UserStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Neither Activity lifetime nor an unprotected coroutine delay is a delivery
 * guarantee. A private immutable one-shot alarm survives process eviction;
 * a bounded partial wake lock keeps the normal short local path accurate
 * even during deep sleep and exact-alarm permission denial.
 */
internal object AutoReplyAlarm {
    const val ACTION = "com.shomer.messages.AUTO_REPLY_DUE"
    private const val MAX_TICKETS = 64
    private const val PREFS = "auto_reply_tickets"
    private const val HANDOFF_BUDGET_MS = 8_000L
    private const val MAX_WAKE_MS = 150_000L
    private val lock = Any()

    @Volatile private var cachedBootCount: Int? = null
    fun bootCount(context: Context): Int = cachedBootCount ?: synchronized(lock) {
        cachedBootCount ?: runCatching {
            Settings.Global.getInt(context.contentResolver, "boot_count", -1)
        }.getOrDefault(-1).also { cachedBootCount = it }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun key(id: Long) = "source_$id"
    private fun diagnostic(context: Context, detail: String) {
        com.shomer.messages.util.DiagLog.log(context, "auto-reply", detail)
    }
    private fun fresh(context: Context, ticket: AutoReplyTicket) =
        ticket.fresh(SystemClock.elapsedRealtime(), System.currentTimeMillis(), bootCount(context))

    private fun reserve(context: Context, ticket: AutoReplyTicket): Boolean = synchronized(lock) {
        if (!fresh(context, ticket)) {
            diagnostic(context, "ticket admission expired")
            return@synchronized false
        }
        val store = prefs(context)
        val editor = store.edit()
        var remaining = 0
        for ((name, raw) in store.all) {
            val previous = AutoReplyTicket.decode(raw as? String)
            if (previous == null || !fresh(context, previous)) editor.remove(name)
            else {
                if (previous.messageId == ticket.messageId) return@synchronized false
                remaining++
            }
        }
        if (remaining >= MAX_TICKETS) {
            diagnostic(context, "ticket admission capacity reached")
            return@synchronized false
        }
        // Refuse to send when the one-use admission could not be committed.
        editor.putString(key(ticket.messageId), ticket.encode()).commit().also {
            if (!it) diagnostic(context, "ticket admission persistence failed")
        }
    }

    /** Both the timer and the alarm use this same durable, one-use claim. */
    private fun claim(context: Context, messageId: Long, nonce: String): AutoReplyTicket? = synchronized(lock) {
        val store = prefs(context)
        val entry = AutoReplyTicket.decode(store.getString(key(messageId), null))
            ?.takeIf { it.messageId == messageId && it.nonce == nonce } ?: return@synchronized null
        val now = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        val boot = bootCount(context)
        if (!entry.fresh(now, wall, boot)) {
            store.edit().remove(key(messageId)).commit()
            diagnostic(context, "ticket dispatch expired or boot/clock changed")
            return@synchronized null
        }
        if (!entry.ready(now, wall, boot)) return@synchronized null
        if (!store.edit().remove(key(messageId)).commit()) {
            diagnostic(context, "ticket claim persistence failed")
            return@synchronized null
        }
        entry
    }

    private fun pending(context: Context, messageId: Long, nonce: String, create: Boolean): PendingIntent? {
        val intent = Intent(context, AutoReplyDueReceiver::class.java).apply {
            action = ACTION
            data = Uri.Builder().scheme("dsms-callback").authority("auto-reply")
                .appendPath(messageId.toString()).appendPath(nonce).build()
            putExtra("message_id", messageId)
            putExtra("nonce", nonce)
        }
        return PendingIntent.getBroadcast(context, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT or
                (if (create) 0 else PendingIntent.FLAG_NO_CREATE))
    }

    @SuppressLint("MissingPermission")
    private fun setAlarm(context: Context, ticket: AutoReplyTicket) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = pending(context, ticket.messageId, ticket.nonce, true) ?: return
        try {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms())
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, ticket.dueAt, pi)
            else am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, ticket.dueAt, pi)
        } catch (_: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, ticket.dueAt, pi)
        }
    }

    private fun cancelAlarm(context: Context, messageId: Long, nonce: String) {
        runCatching {
            val pi = pending(context, messageId, nonce, false) ?: return
            context.getSystemService(AlarmManager::class.java)?.cancel(pi)
            pi.cancel()
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun wake(context: Context, millis: Long): PowerManager.WakeLock? = runCatching {
        context.getSystemService(PowerManager::class.java)?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "DMessages:auto-reply")?.apply {
            setReferenceCounted(false)
            acquire(millis.coerceIn(1L, MAX_WAKE_MS))
        }
    }.getOrNull()

    private fun release(wake: PowerManager.WakeLock?) {
        runCatching { if (wake?.isHeld == true) wake.release() }
    }

    /** Called from the live incoming delivery job, before its PendingResult
     * is released. If either scheduling primitive fails the other may work. */
    fun schedule(context: Context, ticket: AutoReplyTicket) {
        val app = context.applicationContext
        if (!reserve(app, ticket)) return
        val wake = wake(app, (ticket.dueAt - SystemClock.elapsedRealtime()).coerceAtLeast(0) + 30_000L)
        if (wake == null) diagnostic(app, "local wake lease unavailable; alarm may still wake")
        runCatching { setAlarm(app, ticket) }.onFailure {
            diagnostic(app, "wake alarm unavailable; bounded local timer only")
        }
        Repo.get(app).scope.launch {
            try {
                var remaining = ticket.dueAt - SystemClock.elapsedRealtime()
                while (remaining > 0) {
                    delay(remaining)
                    remaining = ticket.dueAt - SystemClock.elapsedRealtime()
                }
                dispatch(app, ticket.messageId, ticket.nonce)
            } finally { release(wake) }
        }
    }

    fun receiverWake(context: Context): PowerManager.WakeLock? = wake(context, HANDOFF_BUDGET_MS + 1_000L)
    fun releaseReceiverWake(wake: PowerManager.WakeLock?) = release(wake)

    suspend fun dispatch(context: Context, messageId: Long, nonce: String,
                         startedAt: Long = SystemClock.elapsedRealtime()) {
        try {
            if (!UserStorage.isUnlocked(context)) return
            val ticket = claim(context, messageId, nonce) ?: return
            cancelAlarm(context, messageId, nonce)
            val remaining = HANDOFF_BUDGET_MS - (SystemClock.elapsedRealtime() - startedAt)
            if (remaining <= 0L) {
                diagnostic(context, "ticket dispatch budget expired before carrier handoff")
                return
            }
            val wake = wake(context, remaining + 1_000L)
            try {
                val completed = withTimeoutOrNull(remaining) { Repo.get(context).fireAutoReply(ticket); true }
                if (completed == null) diagnostic(context, "ticket handoff budget expired; not replayed")
            } finally { release(wake) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diagnostic(context, "ticket dispatch failed: ${e.javaClass.simpleName}")
        }
    }
}

/** Only the app's exact immutable one-shot PendingIntent can wake this entry. */
class AutoReplyDueReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AutoReplyAlarm.ACTION || !UserStorage.isUnlocked(context)) return
        val messageId = intent.getLongExtra("message_id", -1L)
        val nonce = intent.getStringExtra("nonce") ?: return
        if (messageId <= 0 || nonce.length != 36) return
        val startedAt = SystemClock.elapsedRealtime()
        val pending = goAsync()
        val app = context.applicationContext
        // AlarmManager's receiver wake lock is not a guarantee for a detached
        // goAsync coroutine. Acquire before returning from onReceive.
        val wake = AutoReplyAlarm.receiverWake(app)
        try {
            Repo.get(app).scope.launch {
                try { AutoReplyAlarm.dispatch(app, messageId, nonce, startedAt) }
                finally {
                    AutoReplyAlarm.releaseReceiverWake(wake)
                    pending.finish()
                }
            }
        } catch (_: Exception) {
            AutoReplyAlarm.releaseReceiverWake(wake)
            pending.finish()
        }
    }
}
