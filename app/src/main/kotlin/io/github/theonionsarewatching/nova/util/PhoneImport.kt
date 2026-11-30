package io.github.theonionsarewatching.nova.util

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Telephony
import androidx.core.app.NotificationCompat
import io.github.theonionsarewatching.nova.R
import io.github.theonionsarewatching.nova.data.ChangeBus
import io.github.theonionsarewatching.nova.data.Repo
import io.github.theonionsarewatching.nova.ui.MainActivity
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
            if (repo.db.messages().count() > 0) return@launch
            if (autoTried) return@launch
            val fp = fingerprint(app)
            if (phoneEmpty(fp)) return@launch   // nothing on the phone: no import, no loop
            autoTried = true
            val sp = Prefs.get(app).sp
            // the last automatic run found nothing to add in this same store: don't loop
            if (sp.getString(KEY_LAST_FP, null) == fp && sp.getInt(KEY_LAST_ADDED, -1) == 0) return@launch
            run(app, manual = false, fp = fp)
        }
    }

    /** Settings > Import from phone. False if another long task is running. */
    fun startManual(ctx: Context): Boolean {
        if (BackgroundTasks.running) return false
        val app = ctx.applicationContext
        BackgroundTasks.scope.launch { run(app, manual = true, fp = null) }
        return true
    }

    private suspend fun run(app: Context, manual: Boolean, fp: String?) {
        val bt = BackgroundTasks
        // toast at the end only for a manual run; the notification says it either way
        if (!bt.start(app, R.string.import_title,
                if (manual) R.string.import_finished else 0, if (manual) R.string.import_failed else 0)) return
        val repo = Repo.get(app)
        val before = runCatching { repo.db.messages().count() }.getOrDefault(0)
        var ok = false
        var added = 0
        try {
            show(app, -1, null)
            var last = 0L
            repo.importFromTelephony(onProgress = { }) { phase, n, m ->
                val now = System.currentTimeMillis()
                if (now - last < 700 && n < m) return@importFromTelephony
                last = now
                val pct = if (phase == 1 && m > 0) (n * 100L / m).toInt().coerceIn(0, 100) else -1
                bt.report(pct, null)
                show(app, pct, if (phase == 1) app.getString(R.string.import_n_of_m, n, m) else null)
            }
            repo.runElementBacklog()
            added = (repo.db.messages().count() - before).coerceAtLeast(0)
            ok = true
        } catch (_: Exception) {
        }
        if (!manual && !fp.isNullOrEmpty() && ok) {
            Prefs.get(app).sp.edit().putString(KEY_LAST_FP, fp).putInt(KEY_LAST_ADDED, added).apply()
        }
        Prefs.get(app).importDone = true
        Prefs.get(app).dbRebuilt = false
        done(app, ok, added)
        bt.finish(ok)
        ChangeBus.ping()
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

    private fun done(ctx: Context, ok: Boolean, added: Int) = try {
        channel(ctx)
        val text = if (ok) ctx.resources.getQuantityString(R.plurals.import_notif_added, added, added)
            else ctx.getString(R.string.import_failed)
        val b = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(ctx.getString(if (ok) R.string.import_finished else R.string.import_title))
            .setContentText(text)
            .setOngoing(false)
            .setAutoCancel(true)
            .setSilent(true)
            .setContentIntent(openApp(ctx))
            .setTimeoutAfter(60_000L)
        nm(ctx).notify(NOTIF_ID, b.build())
    } catch (_: Exception) {}

    private fun nm(ctx: Context) = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
}
