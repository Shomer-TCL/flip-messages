package com.shomer.messages.sms

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.DatabaseUtils
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Telephony
import android.telephony.SmsManager
import com.google.android.mms.pdu_alt.DeliveryInd
import com.google.android.mms.pdu_alt.NotificationInd
import com.google.android.mms.pdu_alt.PduHeaders
import com.google.android.mms.pdu_alt.PduParser
import com.google.android.mms.pdu_alt.PduPersister
import com.google.android.mms.pdu_alt.ReadOrigInd
import com.klinker.android.send_message.MmsReceivedReceiver
import com.shomer.messages.util.DiagLog
import com.shomer.messages.util.MmsUserAgent
import com.android.mms.service_alt.DownloadRequest
import com.android.mms.service_alt.MmsConfig
import com.google.android.mms.pdu_alt.RetrieveConf
import com.shomer.messages.data.Repo
import kotlinx.coroutines.launch
import java.io.File
import java.util.Collections
import java.util.UUID

/**
 * Incoming MMS, handled by us instead of the engine's PushReceiver.
 *
 * WHY: the engine's downloader forwards only MMS_CONFIG_HTTP_PARAMS to the
 * platform. The platform sets the outgoing User-Agent from
 * MMS_CONFIG_USER_AGENT in the *config overrides bundle* — that is the channel
 * that produced "HTTP: User-Agent=vzmmms1.0" in the carrier app's own logs.
 * We cannot inject that key through the engine, so we make the download call
 * ourselves.
 *
 * 0.9.52 FIX — the 0.9.51 regression ("no MMS comes in"): the engine's
 * PushReceiver appends the transaction ID to the content location when the
 * location ends in '=' and the carrier config asks for it
 * (MMS_CONFIG_APPEND_TRANSACTION_ID). Verizon's MMSC URLs end in '=' and
 * REQUIRE the appended ID — downloading from the bare location fails every
 * time. 0.9.51 downloaded from the bare location. This class now mirrors the
 * engine's URL handling exactly, and also mirrors its delivery/read-indication
 * thread matching, its transaction-ID duplicate check, and its wakelock on the
 * completion leg.
 *
 * Downloads are persisted by the engine's persister on the original SIM.
 * A retrieval acknowledgment is issued only for a successful persisted result.
 */
class MmsPushReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val um = context.getSystemService(android.os.UserManager::class.java)
        if (um != null && !um.isUserUnlocked) return
        val data = intent.getByteArrayExtra("data") ?: return
        val subId = intent.getIntExtra("subscription", -1)
        DiagLog.log(
            context, "mms-push",
            "wap push: ${data.size} bytes, type=${intent.type}, subId=$subId"
        )
        val pending = goAsync()
        Thread {
            try {
                handle(context, data, subId)
            } catch (e: Exception) {
                DiagLog.log(context, "mms-push", "handling failed: $e")
            } finally {
                try { pending.finish() } catch (_: Exception) {}
            }
        }.start()
    }

    private fun handle(context: Context, data: ByteArray, subId: Int) {
        val pdu = PduParser(data, true).parse()
        if (pdu == null) {
            DiagLog.log(context, "mms-push", "unparseable WAP push")
            return
        }
        val persister = PduPersister.getPduPersister(context)
        when (pdu.messageType) {
            PduHeaders.MESSAGE_TYPE_DELIVERY_IND,
            PduHeaders.MESSAGE_TYPE_READ_ORIG_IND -> {
                // Match to the sent message for thread assignment. A miss is NO
                // LONGER fatal: Repo.handleMmsIndication matches independently
                // on "m_id AND msg_box = SENT", which succeeds in cases this
                // "m_id AND m_type = SEND_REQ" lookup misses. Dropping here
                // threw away reports that the second matcher could have used.
                val threadId = findThreadId(context, pdu, pdu.messageType)
                val uri = persister.persist(
                    pdu, Telephony.Mms.Inbox.CONTENT_URI, true, true, null, subId
                )
                if (threadId == -1L) {
                    DiagLog.log(
                        context, "mms-push",
                        "indication type=${pdu.messageType} matched no sent thread — " +
                            "persisted anyway for the m_id matcher"
                    )
                }
                if (threadId != -1L) {
                    try {
                        val values = ContentValues(1)
                        values.put(Telephony.Mms.THREAD_ID, threadId)
                        context.contentResolver.update(uri, values, null, null)
                    } catch (e: Exception) {
                        DiagLog.log(context, "mms-push", "indication thread update failed: $e")
                    }
                }
                DiagLog.log(
                    context, "mms-push",
                    "indication persisted (type=${pdu.messageType}, thread=$threadId)"
                )
                // 0.9.52 REGRESSION FIX: in 0.9.50 the engine's PushReceiver
                // persisted the read/delivery indication AND the downstream
                // chain ran Repo.handleMmsIndication, which applied the status.
                // Our receiver persisted it but never applied it, so read
                // reports stopped updating. Apply it here, matching 0.9.50.
                val indId = uri?.lastPathSegment?.toLongOrNull()
                if (indId != null) {
                    kotlinx.coroutines.runBlocking {
                        try {
                            com.shomer.messages.data.Repo
                                .get(context).applyMmsIndication(indId, pdu.messageType)
                        } catch (e: Exception) {
                            DiagLog.log(context, "mms-push", "indication apply failed: $e")
                        }
                    }
                }
            }
            PduHeaders.MESSAGE_TYPE_NOTIFICATION_IND -> {
                val nInd = pdu as NotificationInd
                val sm = smsManagerFor(subId)

                // THE 0.9.51 BUG: Verizon content locations end in '=' and the
                // MMSC requires the transaction ID appended before download.
                // Mirror the engine: modify the PDU before persisting so the
                // stored ct_l is the effective URL.
                val rawLocation = nInd.contentLocation?.let { String(it) }
                val appendWanted = carrierWantsTransactionId(context, sm)
                val loc = nInd.contentLocation
                if (appendWanted && loc != null && loc.isNotEmpty() &&
                    loc[loc.size - 1] == '='.code.toByte()
                ) {
                    val trId = nInd.transactionId
                    if (trId != null && trId.isNotEmpty()) {
                        nInd.contentLocation = loc + trId
                    }
                }
                val location = nInd.contentLocation?.let { String(it) }
                if (location.isNullOrBlank()) {
                    DiagLog.log(context, "mms-push", "notification with no content location")
                    return
                }
                DiagLog.log(
                    context, "mms-push",
                    "notification-ind: raw=$rawLocation append=$appendWanted effective=$location"
                )
                val transactionId = nInd.transactionId?.let { String(it) } ?: ""
                if (isDuplicate(context, transactionId) ||
                    !downloadedLocations.add(location)
                ) {
                    DiagLog.log(
                        context, "mms-push",
                        "duplicate notification (tr_id=$transactionId) — ignored"
                    )
                    return
                }
                val uri = persister.persist(
                    pdu, Telephony.Mms.Inbox.CONTENT_URI, true, true, null, subId
                )
                val auto = com.shomer.messages.util.Prefs
                    .get(context).autoDownloadMms
                if (!auto) {
                    // Auto-download off: leave the notification-ind in the
                    // provider undownloaded and ingest it directly as a
                    // tappable "download" stub. (0.9.55 bounced this through
                    // the engine's MmsReceivedReceiver, whose onReceive
                    // expects a downloaded file — crashing on the missing
                    // extras and never showing anything.)
                    DiagLog.log(
                        context, "mms-push",
                        "notification persisted, auto-download OFF -> stub (tr_id=$transactionId)"
                    )
                    val rowId = uri?.lastPathSegment?.toLongOrNull()
                    if (rowId != null) {
                        kotlinx.coroutines.runBlocking {
                            try {
                                com.shomer.messages.data.Repo
                                    .get(context).ingestNotificationStub(rowId)
                            } catch (e: Exception) {
                                DiagLog.log(context, "mms-push", "stub ingest failed: $e")
                            }
                        }
                    }
                    return
                }
                DiagLog.log(
                    context, "mms-push",
                    "notification persisted -> downloading (tr_id=$transactionId)"
                )
                download(context, sm, location, transactionId, uri, subId)
            }
            else -> {
                DiagLog.log(context, "mms-push", "ignored push type=${pdu.messageType}")
            }
        }
    }

    private fun smsManagerFor(subId: Int): SmsManager = try {
        if (Build.VERSION.SDK_INT >= 22 && subId >= 0) {
            @Suppress("DEPRECATION")
            SmsManager.getSmsManagerForSubscriptionId(subId)
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        }
    } catch (_: Exception) {
        @Suppress("DEPRECATION")
        SmsManager.getDefault()
    }

    /** Carrier config first (the platform's own answer), engine config second. */
    private fun carrierWantsTransactionId(context: Context, sm: SmsManager): Boolean {
        val fromCarrier = try {
            sm.carrierConfigValues
                ?.getBoolean(SmsManager.MMS_CONFIG_APPEND_TRANSACTION_ID) ?: false
        } catch (e: Exception) {
            DiagLog.log(context, "mms-push", "carrier config read failed: $e")
            false
        }
        val fromEngine = try {
            com.android.mms.MmsConfig.getTransIdEnabled()
        } catch (_: Exception) { false }
        return fromCarrier || fromEngine
    }

    /** ENGINE PARITY: an already-seen transaction ID means a redelivered push. */
    private fun isDuplicate(context: Context, transactionId: String): Boolean = try {
        if (transactionId.isBlank()) false
        else {
            var found = false
            context.contentResolver.query(
                Telephony.Mms.CONTENT_URI, arrayOf(Telephony.Mms._ID),
                "${Telephony.Mms.TRANSACTION_ID} = ?", arrayOf(transactionId), null
            )?.use { c -> found = c.count > 0 }
            found
        }
    } catch (_: Exception) { false }

    /** ENGINE PARITY: match a delivery/read notice to its sent message. */
    private fun findThreadId(context: Context, pdu: Any, type: Int): Long {
        val messageId = try {
            if (type == PduHeaders.MESSAGE_TYPE_DELIVERY_IND) {
                String((pdu as DeliveryInd).messageId)
            } else {
                String((pdu as ReadOrigInd).messageId)
            }
        } catch (_: Exception) { return -1L }
        // NOTE: this string had a stray unbalanced "(" from 0.9.51 until 0.9.69.
        // SQLite threw a syntax error on every call, the exception was swallowed
        // below, -1 came back, and EVERY delivery/read report was dropped as
        // "matches no sent message". That is the whole reason reports worked in
        // 0.9.50 and not after. Keep the parentheses balanced.
        val selection = Telephony.Mms.MESSAGE_ID + "=" +
            DatabaseUtils.sqlEscapeString(messageId) + " AND " +
            Telephony.Mms.MESSAGE_TYPE + "=" +
            PduHeaders.MESSAGE_TYPE_SEND_REQ
        return try {
            context.contentResolver.query(
                Telephony.Mms.CONTENT_URI, arrayOf(Telephony.Mms.THREAD_ID),
                selection, null, "date DESC"
            )?.use { c ->
                // the engine insisted on exactly one match; take the newest
                // instead so a resent message can't wedge reports shut
                if (c.moveToFirst()) c.getLong(0) else -1L
            } ?: -1L
        } catch (e: Exception) {
            DiagLog.log(context, "mms-push", "findThreadId failed: ${e.message}")
            -1L
        }
    }

    /**
     * The download call — the whole point of this class. The overrides bundle
     * carries the client identity (User-Agent / UAProf) from the selected
     * profile in Settings.
     */
    private fun download(
        context: Context, sm: SmsManager, location: String,
        transactionId: String, uri: Uri?, subId: Int
    ) {
        val fileName = "download." + UUID.randomUUID() + ".dat"
        val downloadFile = File(context.cacheDir, fileName)
        val contentUri = Uri.Builder()
            .authority(context.packageName + ".MmsFileProvider")
            .path(fileName)
            .scheme(ContentResolver.SCHEME_CONTENT)
            .build()

        val done = Intent(context, DownloadResultReceiver::class.java).apply {
            action = ACTION_PREFIX + UUID.randomUUID().toString()
            putExtra(MmsReceivedReceiver.EXTRA_FILE_PATH, downloadFile.path)
            putExtra(MmsReceivedReceiver.EXTRA_LOCATION_URL, location)
            putExtra(MmsReceivedReceiver.EXTRA_TRANSACTION_ID, transactionId)
            putExtra(MmsReceivedReceiver.EXTRA_TRIGGER_PUSH, true)
            putExtra(MmsReceivedReceiver.EXTRA_URI, uri)
            putExtra(MmsReceivedReceiver.SUBSCRIPTION_ID, subId)
        }
        val pi = PendingIntent.getBroadcast(
            context, 0, done, PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
        )

        val overrides = Bundle()
        MmsUserAgent.applyToOverrides(context, overrides)

        try {
            context.grantUriPermission(
                context.packageName + ".MmsFileProvider", contentUri,
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) {}

        DiagLog.log(
            context, "mms-push",
            "downloadMultimediaMessage overrides=" +
                (overrides.getString(SmsManager.MMS_CONFIG_USER_AGENT)
                    ?.let { "UA=$it" } ?: "none")
        )
        markDownloadInFlight(transactionId)
        try {
            sm.downloadMultimediaMessage(context, location, contentUri, overrides, pi)
        } catch (e: Exception) {
            inFlight.remove(transactionId)
            pi.cancel()
            downloadFile.delete()
            DiagLog.log(context, "mms-push", "download could not start: ${e.javaClass.simpleName}")
        }
    }

    /** An app-created immutable carrier PendingIntent is the only entry to this receiver. */
    class DownloadResultReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action?.startsWith(ACTION_PREFIX) != true) return
            val unlocked = Build.VERSION.SDK_INT < 24 ||
                context.getSystemService(android.os.UserManager::class.java)?.isUserUnlocked != false
            if (!unlocked) return
            val transaction = intent.getStringExtra(MmsReceivedReceiver.EXTRA_TRANSACTION_ID) ?: return
            val path = intent.getStringExtra(MmsReceivedReceiver.EXTRA_FILE_PATH) ?: return
            val file = runCatching { File(path).canonicalFile }.getOrNull() ?: return
            if (!file.name.matches(Regex("download\\.[0-9a-f-]{36}\\.dat")) ||
                file.parentFile != context.cacheDir.canonicalFile) return
            val location = intent.getStringExtra(MmsReceivedReceiver.EXTRA_LOCATION_URL) ?: return
            val subId = intent.getIntExtra(MmsReceivedReceiver.SUBSCRIPTION_ID, -1)
            val size = file.length()
            if (resultCode != android.app.Activity.RESULT_OK || !file.isFile ||
                size !in 1L..(16L * 1024 * 1024)
            ) {
                inFlight.remove(transaction)
                file.delete()
                return
            }

            val pending = goAsync()
            val app = context.applicationContext
            val repo = Repo.get(app)
            repo.scope.launch {
                try {
                    val config = MmsConfig.Overridden(MmsConfig(app, subId), null)
                    val bytes = ByteArray(size.toInt())
                    java.io.DataInputStream(file.inputStream()).use { it.readFully(bytes) }
                    val pdu = PduParser(bytes, config.supportMmsContentDisposition).parse() as? RetrieveConf
                    val from = pdu?.from?.string
                    if (from != null && repo.isNumberBlocked(from)) {
                        app.contentResolver.delete(Telephony.Mms.CONTENT_URI,
                            "m_type = ? AND ct_l = ?", arrayOf("130", location))
                        return@launch
                    }
                    val persisted = DownloadRequest.persist(app, bytes, config, location, transaction, subId, null)
                        ?: return@launch
                    if (pdu != null && (pdu.retrieveStatus == 0 || pdu.retrieveStatus == PduHeaders.RETRIEVE_STATUS_OK) &&
                        transaction.isNotBlank() && (subId >= 0 || Build.VERSION.SDK_INT < 24)
                    ) {
                        sendRetrievedNotifyResp(app, transaction, subId)
                    }
                    repo.notePersistedIncomingMms(persisted)
                } catch (e: Exception) {
                    DiagLog.log(app, "mms-push", "download persistence failed: ${e.javaClass.simpleName}")
                } finally {
                    inFlight.remove(transaction)
                    file.delete()
                    com.android.mms.transaction.DownloadManager.finishDownload(location)
                    pending.finish()
                }
            }
        }

        private fun sendRetrievedNotifyResp(context: Context, trId: String, subId: Int) {
            try {
                val ind = com.google.android.mms.pdu_alt.NotifyRespInd(
                    18, /* MMS 1.2 */
                    trId.toByteArray(),
                    com.google.android.mms.pdu_alt.PduHeaders.STATUS_RETRIEVED
                )
                val bytes = com.google.android.mms.pdu_alt.PduComposer(context, ind).make()
                if (bytes == null) {
                    DiagLog.log(context, "mms-delivery", "notify-resp compose failed")
                    return
                }
                val f = File.createTempFile("notify_resp_", ".dat", context.cacheDir)
                f.writeBytes(bytes)
                val uri = android.net.Uri.Builder()
                    .authority(context.packageName + ".MmsFileProvider")
                    .path(f.name)
                    .scheme(android.content.ContentResolver.SCHEME_CONTENT)
                    .build()
                Sender.managerForOutgoing(context, subId)
                    .sendMultimediaMessage(context, uri, null, null, null)
                DiagLog.log(
                    context, "mms-delivery",
                    "notify-resp (retrieved) submitted"
                )
            } catch (e: Exception) {
                DiagLog.log(
                    context, "mms-delivery",
                    "notify-resp could not submit: ${e.javaClass.simpleName}"
                )
            }
        }
    }

    companion object {
        // downloads currently running, keyed by transaction id — lets the
        // sync-path fallback see that the push receiver is already on it,
        // instead of firing a second download of the same message
        private val inFlight: MutableMap<String, Long> =
            Collections.synchronizedMap(HashMap<String, Long>())

        fun markDownloadInFlight(transactionId: String?) {
            if (!transactionId.isNullOrBlank()) inFlight[transactionId] = System.currentTimeMillis()
        }

        fun isDownloadInFlight(transactionId: String?): Boolean {
            if (transactionId.isNullOrBlank()) return false
            val t = inFlight[transactionId] ?: return false
            return System.currentTimeMillis() - t < 90_000L
        }

        private const val ACTION_PREFIX =
            "com.shomer.messages.MMS_DOWNLOADED."
        private val downloadedLocations: MutableSet<String> =
            Collections.synchronizedSet(HashSet<String>())

        /** Tap-to-download entry point for a stub the user chose to fetch. */
        fun fetch(
            context: Context, location: String, transactionId: String,
            uri: Uri?, subId: Int
        ) {
            val self = MmsPushReceiver()
            self.download(
                context.applicationContext,
                self.smsManagerFor(subId), location, transactionId, uri, subId
            )
        }
    }
}
