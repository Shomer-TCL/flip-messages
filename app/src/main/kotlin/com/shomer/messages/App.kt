package com.shomer.messages

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import com.shomer.messages.util.AutoRetry
import com.shomer.messages.util.UserStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.Telephony
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import com.shomer.messages.data.Repo
import com.shomer.messages.notify.NotificationHelper

class App : Application(), ImageLoaderFactory {

    private val handler = Handler(Looper.getMainLooper())
    private var pendingSync: Runnable? = null
    private var pendingSyncSince = 0L
    // Kept as a field: SharedPreferences listeners are weakly held.
    private val reactionPrefListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == com.shomer.messages.util.ReactionSettings.KEY) {
                val repoR = Repo.get(this)
                repoR.scope.launch {
                    try {
                        repoR.refreshAllConversationSummaries()
                        com.shomer.messages.data.ChangeBus.ping()
                    } catch (_: Exception) {}
                }
            }
        }

    private var unlockedStarted = false
    private var unlockReceiver: BroadcastReceiver? = null

    override fun onCreate() {
        super.onCreate()
        // Always on: keep the TCL flip phone's MenuBar strip out of every activity's window.
        com.shomer.messages.util.TclMenuBar.install(this)
        if (Build.VERSION.SDK_INT >= 24 && !UserStorage.isUnlocked(this)) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == Intent.ACTION_USER_UNLOCKED) startUnlocked()
                }
            }
            ContextCompat.registerReceiver(this, receiver, IntentFilter(Intent.ACTION_USER_UNLOCKED),
                ContextCompat.RECEIVER_NOT_EXPORTED)
            unlockReceiver = receiver
        }
        // Covers a user unlock between the initial check and registration.
        startUnlocked()
    }

    // Called on the main thread by App and BootReceiver.
    internal fun startUnlocked() {
        if (unlockedStarted || !UserStorage.isUnlocked(this)) return
        unlockedStarted = true
        unlockReceiver?.let { unregisterReceiver(it) }
        unlockReceiver = null
        val debuggable =
            (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (debuggable) {
            com.shomer.messages.util.Perf.startWatchdog(this)
            // main-thread disk/DB work is the usual cause of a UI stall — have
            // the platform name the offender instead of us guessing
            android.os.StrictMode.setThreadPolicy(
                android.os.StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads().detectDiskWrites().detectCustomSlowCalls()
                    .penaltyLog()
                    .build()
            )
        }
        // set the app's light/dark mode before ANY screen is created
        try { com.shomer.messages.ui.ThemeUtils.applyNightMode(this) } catch (_: Exception) {}
        com.shomer.messages.util.Formatters.init(this)
        com.shomer.messages.util.PhoneUtils.init(this)
        // soft keys work from the first start on the TCL Flip 2 (no setup)
        try { com.shomer.messages.util.SoftkeyAuto.applyIfNeeded(this) } catch (_: Exception) {}
        kotlinx.coroutines.CoroutineScope(Dispatchers.Main.immediate).launch {
            if (com.shomer.messages.data.DatabaseRecovery.ready(this@App)) startDatabaseWork()
        }
    }

    private var databaseWorkStarted = false

    internal fun startDatabaseWork() {
        if (databaseWorkStarted) return
        databaseWorkStarted = true
        com.shomer.messages.data.Repo.get(this).let { repo ->
            repo.backfillPartDims()
            com.shomer.messages.ui.ForwardHandoff.pruneLater(this, repo)
            com.shomer.messages.ui.ThreadShareHandoff.pruneLater(this, repo)
            repo.scope.launch { com.shomer.messages.ui.ExternalShareSnapshot.prune(this@App) }
        }
        com.shomer.messages.util.MmsUserAgent.applyToConfig(this)
        // pre-0.9.41 conversations stored "[Photo]"-style snippets; recompute
        // them once so the new italic words show everywhere
        val prefs0 = com.shomer.messages.util.Prefs.get(this)
        // Resize labels moved one step (the old "90%" look is
        // now "100%", the new default). Saved values keep the same real size,
        // so a saved 90% simply reads 100% now. Someone upgrading who never
        // picked a size had the old default (real 1.0, now "110%"): write it
        // down so their look doesn't change. Fresh installs get the new default.
        if (!prefs0.sp.getBoolean("zoom_labels_v2", false)) {
            val upgrading = prefs0.sp.contains("bg_legacy_normalized")
            val e = prefs0.sp.edit()
            if (upgrading && !prefs0.sp.contains("app_zoom")) e.putString("app_zoom", "1.0")
            e.putBoolean("zoom_labels_v2", true).apply()
        }
        // Size now only 80%..120%: snap a saved value outside the list
        prefs0.sp.getString("app_zoom", null)?.let { z ->
            val snapped = com.shomer.messages.util.ZoomSteps.snapZoom(z)
            if (snapped != z) prefs0.sp.edit().putString("app_zoom", snapped).apply()
        }
        // an older version stored the LIGHT app-default background as a
        // literal near-white hex; with dark="same as light" that near-white
        // then carried into dark theme forever. Normalize the legacy
        // constants back to true app default, once.
        if (!prefs0.sp.getBoolean("bg_legacy_normalized", false)) {
            val g = prefs0.chatBg(-1L).trim().uppercase()
            if (g == "#F7F7F7" || g == "#F2F2F3") {
                prefs0.setChatBg(-1L, "")
                com.shomer.messages.util.DiagLog.log(
                    this, "theme", "migrated legacy global light bg '$g' -> app default"
                )
            }
            prefs0.sp.edit().putBoolean("bg_legacy_normalized", true).apply()
        }
        if (!prefs0.phantomsPurged) {
            val repoP = com.shomer.messages.data.Repo.get(this)
            repoP.scope.launch {
                try {
                    repoP.purgePhantomPlaceholders()
                    prefs0.phantomsPurged = true
                } catch (_: Exception) {}
            }
        }
        if (!prefs0.snippetWordsFixed) {
            val repo0 = com.shomer.messages.data.Repo.get(this)
            repo0.scope.launch {
                try {
                    repo0.refreshAllConversationSummaries()
                    prefs0.snippetWordsFixed = true
                } catch (_: Exception) {}
            }
        }
        prefs0.sp.registerOnSharedPreferenceChangeListener(reactionPrefListener)
        com.shomer.messages.util.DiagLog.installCrashHandler(this)
        NotificationHelper.createChannels(this)

        val repo = Repo.get(this)
        repo.cleanRecycleBin()
        repo.recoverInterruptedSends()
        AutoRetry.sweep(this)
        com.shomer.messages.sms.MmsPushReceiver.recoverInterruptedDownloads(this)
        repo.rescheduleAllAlarms()
        com.shomer.messages.util.Reminders.rescheduleAll(this)
        repo.runElementBacklog()
        repo.reconcileSummariesAfterOpen()

        // reconciliation safety net: another app wrote to the telephony store
        val telephonyObserver = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                pendingSync?.let { handler.removeCallbacks(it) }
                val now = android.os.SystemClock.uptimeMillis()
                if (pendingSyncSince == 0L) pendingSyncSince = now
                val r = Runnable {
                    pendingSync = null
                    pendingSyncSince = 0L
                    Repo.get(this@App).syncRecentFromTelephony()
                }
                pendingSync = r
                // A continuous provider stream cannot postpone reconciliation forever.
                handler.postDelayed(r, minOf(2500L, (pendingSyncSince + 5000L - now).coerceAtLeast(0L)))
            }
        }
        try {
            contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, telephonyObserver)
            contentResolver.registerContentObserver(Telephony.Mms.CONTENT_URI, true, telephonyObserver)
        } catch (_: Exception) {}
        // A previous process can die after the provider persisted a row and
        // before Room recorded it. Reconcile without waiting for another SMS.
        repo.syncRecentFromTelephony()

        // Photo changes may keep the SAME URI. Debounce provider notifications,
        // but do not drop the final change behind the normal 60-second throttle.
        val refreshContacts = Runnable { Repo.get(this@App).refreshContactNames(force = true) }
        val contactsObserver = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                handler.removeCallbacks(refreshContacts)
                handler.postDelayed(refreshContacts, 400L)
            }
        }
        try {
            contentResolver.registerContentObserver(
                ContactsContract.AUTHORITY_URI, true, contactsObserver
            )
        } catch (_: Exception) {}
    }

    /** Coil loader: disk/decode only, NO in-memory bitmap cache (low-RAM keypad devices). */
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .components {
                add(com.shomer.messages.ui.ContactPhotoFetcher.Factory())
                add(com.shomer.messages.ui.MediaThumbnailFetcher.Factory())
                add(VideoFrameDecoder.Factory())
                // animated GIFs in bubbles and the viewer
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    add(coil.decode.ImageDecoderDecoder.Factory())
                } else {
                    add(coil.decode.GifDecoder.Factory())
                }
            }
            .memoryCachePolicy(coil.request.CachePolicy.DISABLED)
            .crossfade(false)
            .build()
}
