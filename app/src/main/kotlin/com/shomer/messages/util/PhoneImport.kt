package com.shomer.messages.util

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Telephony
import androidx.core.app.NotificationCompat
import com.shomer.messages.R
import com.shomer.messages.data.ChangeBus
import com.shomer.messages.data.Repo
import com.shomer.messages.data.PhoneImportResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import com.shomer.messages.ui.MainActivity
import kotlinx.coroutines.launch

/**
 * Copies the phone's own SMS/MMS store into the app, in the background, with
 * an ongoing "Import" notification showing progress (no popup). Messages
 * already in the app are skipped (by the phone's message _id, and for SMS also
 * by address + body + time), so it can run any number of times.
 *
 * Runs by itself only when the app has no messages at all and the phone has
 * some. It never loops: if an automatic run added nothing, it isn't tried
 * again until the phone's store changes (count or newest _id).
 */
object PhoneImport {
    private const val CHANNEL = "import"
    private const val NOTIF_ID = 7301
    private const val KEY_LAST_FP = "import_auto_fp"
    private const val KEY_LAST_ADDED = "import_auto_added"
    private const val KEY_PENDING = "import_phone_incomplete"

    /** Phone store fingerprint "smsCount:smsMaxId:mmsCount:mmsMaxId"; "" if unreadable. */
    private fun fingerprint(ctx: Context): String = try {
        fun one(uri: android.net.Uri): String {
            ctx.contentResolver.query(uri, arrayOf("_id"), null, null, "_id DESC")?.use { c ->
                return if (c.moveToFirst()) "${c.count}:${c.getLong(0)}" else "0:0"
            }
            throw IllegalStateException("no cursor")
        }
        one(Telephony.Sms.CONTENT_URI) + ":" + one(Telephony.Mms.CONTENT_URI)
    } catch (_: Exception) { "" }

    /** At most one automatic try per app process, whatever happens. */
    @Volatile private var autoTried = false

    private fun phoneEmpty(fp: String) = fp == "0:0:0:0"

    /** Called on app open: import only when the app is empty and the phone isn't. */
    fun autoIfNeeded(ctx: Context) {
        val bt = BackgroundTasks
        if (bt.running) return
        val app = ctx.applicationContext
        bt.scope.launch {
            val repo = Repo.get(app)
            val prefs = Prefs.get(app)
            val sp = prefs.sp
            val pending = prefs.dbRebuilt || sp.getBoolean(KEY_PENDING, false)
            if (repo.db.messages().count() > 0 && !pending) return@launch
            if (autoTried) return@launch
            val fp = fingerprint(app)
            if (phoneEmpty(fp) && !pending) return@launch
            autoTried = true
            // the last automatic run found nothing to add in this same store: don't loop
            if (!pending && sp.getString(KEY_LAST_FP, null) == fp &&
                sp.getInt(KEY_LAST_ADDED, -1) == 0) return@launch
            val task = begin(app, manual = false) ?: return@launch
            run(app, manual = false, fp = fp, task = task)
        }
    }

    /** Settings > Import from phone. False if another long task is running. */
    fun startManual(ctx: Context): Boolean {
        val app = ctx.applicationContext
        val task = begin(app, manual = true) ?: return false
        BackgroundTasks.scope.launch { run(app, manual = true, fp = null, task = task) }
        return true
    }

    private fun begin(app: Context, manual: Boolean) =
        BackgroundTasks.start(app, R.string.import_title,
            if (manual) R.string.import_finished else 0, if (manual) R.string.import_failed else 0,
            cancellable = manual)

    private suspend fun run(app: Context, manual: Boolean, fp: String?,
                            task: BackgroundTaskState<Context>.Run) {
        var status: PhoneImportResult? = null
        var cancelled = false
        var added = 0
        val prefs = Prefs.get(app)
        try {
            val repo = Repo.get(app)
            val before = repo.db.messages().count()
            show(app, -1, null)
            var last = 0L
            val result = repo.importFromTelephony(onProgress = { }, cancelled = { task.cancelRequested }) { phase, n, m ->
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - last < 700 && n < m) return@importFromTelephony
                last = now
                val pct = if (phase == 1 && m > 0) (n * 100L / m).toInt().coerceIn(0, 100) else -1
                task.report(pct, null)
                show(app, pct, if (phase == 1) app.getString(R.string.import_n_of_m, n, m) else null)
            }
            added = (repo.db.messages().count() - before).coerceAtLeast(0)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (task.cancelRequested) throw CancellationException("Phone import cancelled")
            // No suspensions after recording successful completion.
            status = result
            if (result.complete) {
                prefs.importDone = true
                prefs.dbRebuilt = false
                val edit = prefs.sp.edit().remove(KEY_PENDING)
                if (!manual && !fp.isNullOrEmpty()) edit.putString(KEY_LAST_FP, fp).putInt(KEY_LAST_ADDED, added)
                edit.apply()
            } else prefs.sp.edit().putBoolean(KEY_PENDING, true).apply()
            repo.runElementBacklog()
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        } catch (_: Exception) {
            prefs.sp.edit().putBoolean(KEY_PENDING, true).apply()
        } finally {
            val ok = !cancelled && status?.complete == true
            val text = when {
                cancelled -> app.getString(R.string.import_cancelled_kept)
                ok -> app.resources.getQuantityString(R.plurals.import_notif_added, added, added)
                status == null -> app.getString(R.string.import_failed)
                else -> app.getString(
                    R.string.import_store_outcomes,
                    app.getString(if (status.smsComplete) R.string.import_store_complete else R.string.import_store_incomplete),
                    app.getString(if (status.mmsComplete) R.string.import_store_complete else R.string.import_store_incomplete)
                )
            }
            done(app, ok, text)
            task.finish(ok, message = text.takeIf { manual }, cancelled = cancelled)
            ChangeBus.ping()
        }
    }

    private fun channel(ctx: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL) == null) {
            val ch = NotificationChannel(CHANNEL, ctx.getString(R.string.channel_import),
                NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
    }

    private fun openApp(ctx: Context): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val f = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        return PendingIntent.getActivity(ctx, NOTIF_ID, i, f or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun show(ctx: Context, pct: Int, text: String?) = try {
        channel(ctx)
        val b = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(ctx.getString(R.string.import_title))
            .setContentText(text ?: ctx.getString(R.string.import_notif_running))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openApp(ctx))
            .setProgress(100, pct.coerceAtLeast(0), pct < 0)
        nm(ctx).notify(NOTIF_ID, b.build())
    } catch (_: Exception) {}

    private fun done(ctx: Context, ok: Boolean, text: String) = try {
        channel(ctx)
        val b = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(ctx.getString(if (ok) R.string.import_finished else R.string.import_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(false)
            .setAutoCancel(true)
            .setSilent(true)
            .setContentIntent(openApp(ctx))
            .setTimeoutAfter(60_000L)
        nm(ctx).notify(NOTIF_ID, b.build())
    } catch (_: Exception) {}

    private fun nm(ctx: Context) = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
}
