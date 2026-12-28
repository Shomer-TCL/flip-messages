package com.shomer.messages.sms

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.DatabaseUtils
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telephony.SubscriptionManager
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
import com.android.mms.service_alt.MmsConfig
import com.google.android.mms.pdu_alt.RetrieveConf
import com.shomer.messages.data.ProviderMessageIdentity
import com.shomer.messages.data.Repo
import kotlinx.coroutines.launch
import java.io.File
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
        if (!com.shomer.messages.util.UserStorage.isUnlocked(context)) return
        if (intent.action != Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION) return
        if (!ownsSmsRole(context)) return
        val data = intent.getByteArrayExtra("data") ?: return
        val subId = intent.getIntExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, intent.getIntExtra("subscription", -1))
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
                val sm = if (subId >= 0) runCatching { Sender.managerForOutgoing(context, subId) }.getOrNull() else null

                // THE 0.9.51 BUG: Verizon content locations end in '=' and the
                // MMSC requires the transaction ID appended before download.
                // Mirror the engine: modify the PDU before persisting so the
                // stored ct_l is the effective URL.
                val appendWanted = sm?.let { carrierWantsTransactionId(context, it) } == true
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
                val transaction = nInd.transactionId?.let { String(it) }.orEmpty()
                val id = synchronized(pushLock) {
                    val matches = copies(context, subId, location, transaction)
                    if (matches.any { it.type == 132 }) return
                    matches.firstOrNull { it.type == 130 }?.id ?: persister.persist(
                        pdu, Telephony.Mms.Inbox.CONTENT_URI, true, true, null, subId
                    )?.lastPathSegment?.toLongOrNull()?.also { newId ->
                        // Remember the receiving SIM in case the provider
                        // substitutes its own default for a failed/unknown value.
                        val identity = lineKey(newId, location, transaction)
                        prefs(context).edit().putInt(identity, subId).apply()
                        if (subId >= 0) runCatching {
                            context.contentResolver.update(rowUri(newId), ContentValues().apply {
                                put("sub_id", subId)
                            }, null, null)
                        }
                    }
                } ?: return
                val sameLine = notification(context, id)?.sim == subId
                if (!sameLine || !com.shomer.messages.util.Prefs.get(context).autoDownloadMms ||
                    !startAutomatic(context, id)
                ) kotlinx.coroutines.runBlocking { Repo.get(context).ingestNotificationStub(id) }
            }
            else -> {
                DiagLog.log(context, "mms-push", "ignored push type=${pdu.messageType}")
            }
        }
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
        transactionId: String, source: MmsDownloadPolicy.Source, token: String
    ): Boolean {
        val fileName = "download.$token.dat"
        val downloadFile = File(context.cacheDir, fileName)
        val contentUri = Uri.Builder()
            .authority(context.packageName + ".MmsFileProvider")
            .path(fileName)
            .scheme(ContentResolver.SCHEME_CONTENT)
            .build()

        val done = Intent(context, DownloadResultReceiver::class.java).apply {
            action = ACTION_PREFIX + token
            putExtra(MmsReceivedReceiver.EXTRA_FILE_PATH, downloadFile.path)
            putExtra(MmsReceivedReceiver.EXTRA_LOCATION_URL, location)
            putExtra(MmsReceivedReceiver.EXTRA_TRANSACTION_ID, transactionId)
            putExtra(MmsReceivedReceiver.EXTRA_TRIGGER_PUSH, true)
            putExtra(MmsReceivedReceiver.EXTRA_URI, rowUri(source.id))
            putExtra(MmsReceivedReceiver.SUBSCRIPTION_ID, source.sim)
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
        try {
            sm.downloadMultimediaMessage(context, location, contentUri, overrides, pi)
        } catch (e: Exception) {
            pi.cancel()
            downloadFile.delete()
            failed(context, source, token)
            return false
        }
        Handler(Looper.getMainLooper()).postDelayed({
            Repo.get(context).scope.launch {
                if (failed(context, source, token, timeout = true)) downloadFile.delete()
            }
        }, MmsDownloadPolicy.TIMEOUT)
        return true
    }

    /** An app-created immutable carrier PendingIntent is the only entry to this receiver. */
    class DownloadResultReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action?.startsWith(ACTION_PREFIX) != true) return
            val receivedAt = android.os.SystemClock.elapsedRealtime()
            if (!com.shomer.messages.util.UserStorage.isUnlocked(context) || !ownsSmsRole(context)) return
            val transaction = intent.getStringExtra(MmsReceivedReceiver.EXTRA_TRANSACTION_ID) ?: return
            val path = intent.getStringExtra(MmsReceivedReceiver.EXTRA_FILE_PATH) ?: return
            val file = runCatching { File(path).canonicalFile }.getOrNull() ?: return
            if (file.parentFile != context.cacheDir.canonicalFile) return
            val location = intent.getStringExtra(MmsReceivedReceiver.EXTRA_LOCATION_URL) ?: return
            val subId = intent.getIntExtra(MmsReceivedReceiver.SUBSCRIPTION_ID, -1)
            val token = intent.action?.removePrefix(ACTION_PREFIX)?.takeIf(::isToken) ?: return
            if (file.name != "download.$token.dat") return
            val id = intent.getParcelableExtra<Uri>(MmsReceivedReceiver.EXTRA_URI)
                ?.takeIf { it.scheme == "content" && it.authority == "mms" }
                ?.lastPathSegment?.toLongOrNull()?.takeIf { it > 0 } ?: return
            val ok = resultCode == android.app.Activity.RESULT_OK
            val pending = goAsync()
            val app = context.applicationContext
            val repo = Repo.get(app)
            repo.scope.launch {
                var source: MmsDownloadPolicy.Source? = null
                var created: Long? = null
                var done = false
                try {
                    val exact = notification(app, id)?.takeIf {
                        it.sim == subId && it.location == location && it.transaction == transaction
                    } ?: return@launch
                    val attempt = beginCompletion(app, exact, token) ?: return@launch
                    source = exact
                    val size = file.length()
                    if (!ok || !file.isFile || size !in 1L..(16L * 1024 * 1024)) return@launch
                    val config = MmsConfig.Overridden(MmsConfig(app, subId), null)
                    val bytes = ByteArray(size.toInt())
                    java.io.DataInputStream(file.inputStream()).use { it.readFully(bytes) }
                    val pdu = PduParser(bytes, config.supportMmsContentDisposition).parse() as? RetrieveConf
                        ?: return@launch
                    if (pdu.retrieveStatus != 0 && pdu.retrieveStatus != PduHeaders.RETRIEVE_STATUS_OK) return@launch
                    val from = pdu.from?.string
                    if (from != null && repo.isNumberBlocked(from)) {
                        done = removeVerifiedStub(app, exact)
                        if (done) clear(app, exact, token)
                        return@launch
                    }
                    // The library helper mutates rows by transaction/location alone.
                    // Persist a valid payload and verify its exact inbox row instead.
                    val numeric = PduPersister.getPduPersister(app)
                        .persist(pdu, Telephony.Mms.Inbox.CONTENT_URI, true, true, null, subId)
                        ?.lastPathSegment?.toLongOrNull()?.takeIf { it > 0 && it != id } ?: return@launch
                    created = numeric
                    val target = rowUri(numeric)
                    val metadata = ContentValues().apply {
                        put("date", System.currentTimeMillis() / 1000)
                        if (pdu.date > 0) put("date_sent", pdu.date)
                        put("ct_l", exact.location); put("tr_id", exact.transaction); put("sub_id", exact.sim)
                        put("read", 0); put("seen", 0)
                    }
                    if (app.contentResolver.update(target, metadata, null, null) != 1 ||
                        copies(app, subId, location, transaction).none { it.id == numeric && it.type == 132 }
                    ) return@launch
                    done = true
                    if (transaction.isNotBlank()) sendRetrievedNotifyResp(app, transaction, subId)
                    // Only this authenticated carrier callback may suppress the
                    // alert for the exact row it just persisted. Keep the stub
                    // and its lease recoverable until ingestion has run.
                    if (repo.notePersistedIncomingMms(target,
                        manualDownload = MmsDownloadPolicy.matchesManualResult(attempt, token),
                        expectedParts = pdu.body?.partsNum ?: 0, newArrival = true,
                        liveReceivedAt = receivedAt) && removeVerifiedStub(app, exact)) {
                        clear(app, exact, token)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DiagLog.log(app, "mms-push", "download persistence failed: ${e.javaClass.simpleName}")
                } finally {
                    val owner = source != null
                    val anotherHandlerOwnsFile = synchronized(leaseLock) {
                        if (owner) { completing.remove(token); false } else token in completing
                    }
                    if (!done && owner) {
                        created?.let { runCatching { app.contentResolver.delete(rowUri(it), null, null) } }
                        source?.let { failed(app, it, token) }
                    }
                    if (!anotherHandlerOwnsFile) file.delete()
                    pending.finish()
                }
            }
        }

        private fun sendRetrievedNotifyResp(context: Context, trId: String, subId: Int) {
            if (!ownsSmsRole(context) || !hasExactLine(context, subId) ||
                !com.shomer.messages.util.Prefs.get(context).respondToDeliveryRequests) return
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
        private const val ACTION_PREFIX = "com.shomer.messages.MMS_DOWNLOADED."
        private val pushLock = Any()
        private val leaseLock = Any()
        private val completing = HashSet<String>()
        private val scheduledRecovery = HashSet<String>()
        private const val RECOVERY_WINDOW_SECONDS = 48 * 60 * 60L
        private const val MAX_RECOVERY_ROWS = 64

        private fun ownsSmsRole(c: Context): Boolean = runCatching {
            Telephony.Sms.getDefaultSmsPackage(c) == c.packageName
        }.getOrDefault(false)

        private fun hasExactLine(c: Context, sim: Int): Boolean {
            if (sim < 0) return false
            return try {
                c.getSystemService(SubscriptionManager::class.java)
                    ?.getActiveSubscriptionInfo(sim)?.subscriptionId == sim
            } catch (_: SecurityException) {
                false
            } catch (_: RuntimeException) {
                false
            }
        }

        private val tokenPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private fun isToken(value: String): Boolean = tokenPattern.matches(value)
        internal data class Copy(val id: Long, val type: Int)

        private fun rowUri(id: Long) = ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, id)

        internal fun copies(context: Context, sim: Int, location: String?, tx: String?): List<Copy> {
            if (sim < 0 || location.isNullOrBlank()) return emptyList()
            return runCatching {
                context.contentResolver.query(Telephony.Mms.CONTENT_URI, arrayOf("_id", "m_type"),
                    "msg_box = 1 AND sub_id = ? AND ct_l = ? AND COALESCE(tr_id,'') = ? AND " +
                        "(m_type = 130 OR (m_type = 132 AND COALESCE(retr_st,0) IN (0,128)))",
                    arrayOf(sim.toString(), location, tx.orEmpty()), "_id ASC")
                    ?.use { c -> buildList { while (c.moveToNext()) add(Copy(c.getLong(0), c.getInt(1))) } }.orEmpty()
            }.getOrDefault(emptyList())
        }

        private fun notification(context: Context, id: Long): MmsDownloadPolicy.Source? = runCatching {
            context.contentResolver.query(rowUri(id), arrayOf("sub_id", "ct_l", "tr_id", "date", "m_type", "msg_box"),
                null, null, null)?.use { c ->
                if (!c.moveToFirst() || c.isNull(0) || c.getInt(0) < 0 ||
                    c.getInt(4) != 130 || c.getInt(5) != Telephony.Mms.MESSAGE_BOX_INBOX) return@use null
                val location = c.getString(1)?.takeIf { it.isNotBlank() } ?: return@use null
                val sim = c.getInt(0)
                val transaction = c.getString(2).orEmpty()
                val pushedSim = prefs(context).getInt(lineKey(id, location, transaction), sim)
                if (pushedSim != sim) return@use null
                MmsDownloadPolicy.Source(id, sim, location, transaction, c.getLong(3))
            }
        }.getOrNull()

        private fun discard(context: Context, s: MmsDownloadPolicy.Source) = runCatching {
            context.contentResolver.delete(rowUri(s.id),
                "m_type = 130 AND msg_box = 1 AND sub_id = ? AND ct_l = ? AND COALESCE(tr_id,'') = ? AND date = ?",
                arrayOf(s.sim.toString(), s.location, s.transaction, s.date.toString())) == 1
        }.getOrDefault(false)

        private suspend fun removeVerifiedStub(c: Context, source: MmsDownloadPolicy.Source): Boolean {
            val stamp = ProviderMessageIdentity.read(c, true, source.id) ?: return false
            if (notification(c, source.id) != source || !discard(c, source)) return false
            prefs(c).edit().remove(lineKey(source.id, source.location, source.transaction)).apply()
            Repo.get(c).removeDownloadedMmsStub(source.id, stamp.fingerprint)
            return true
        }

        /** A payload healed locally; retire only an unambiguously paired indication. */
        internal suspend fun finishLocalRecovery(c: Context, id: Long) {
            val row = ProviderMessageIdentity.read(c, true, id) ?: return
            val location = row.cells["ct_l"]?.takeIf { it.isNotBlank() } ?: return
            val transaction = row.cells["tr_id"].orEmpty()
            if (!row.isIncoming || row.line < 0 || row.cells["m_type"] != "132") return
            val matches = copies(c, row.line, location, transaction)
            if (matches.filter { it.type == 132 }.singleOrNull()?.id != id) return
            val stubId = matches.filter { it.type == 130 }.singleOrNull()?.id ?: return
            val source = notification(c, stubId) ?: return
            val state = synchronized(leaseLock) { read(c, source) }
            if (removeVerifiedStub(c, source)) state?.token?.let { clear(c, source, it) }
        }

        private fun prefs(c: Context) = c.getSharedPreferences("mms_download_attempts", Context.MODE_PRIVATE)
        private fun hashIdentity(vararg components: Any): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(
                components.joinToString(0.toChar().toString()).toByteArray()
            ).joinToString("") { "%02x".format(it) }

        private fun key(s: MmsDownloadPolicy.Source) = hashIdentity(s.id, s.sim, s.date, s.location, s.transaction)
        private fun lineKey(id: Long, location: String, tx: String) = "sim-" + hashIdentity(id, location, tx)

        private fun read(c: Context, s: MmsDownloadPolicy.Source): MmsDownloadPolicy.State? {
            val fields = prefs(c).getString(key(s), null)?.split('|') ?: return null
            if (fields.size !in 3..4) return null
            val count = fields[0].toIntOrNull()?.takeIf { it in 0..MmsDownloadPolicy.MAX_AUTO } ?: return null
            val token = fields[1].ifBlank { null }
            if (token != null && !isToken(token)) return null
            return MmsDownloadPolicy.State(count, token, fields[2].toLongOrNull() ?: return null,
                manual = fields.getOrNull(3) == "manual")
        }

        private fun write(c: Context, s: MmsDownloadPolicy.Source, state: MmsDownloadPolicy.State) =
            prefs(c).edit().putString(key(s),
                "${state.count}|${state.token.orEmpty()}|${state.until}|${if (state.manual) "manual" else "auto"}").commit()

        private fun beginCompletion(c: Context, s: MmsDownloadPolicy.Source, token: String): MmsDownloadPolicy.State? =
            synchronized(leaseLock) { read(c, s)?.takeIf { it.token == token && completing.add(token) } }

        private fun clear(c: Context, s: MmsDownloadPolicy.Source, token: String) =
            synchronized(leaseLock) {
                if (read(c, s)?.token == token) prefs(c).edit().remove(key(s))
                    .apply()
            }

        private fun failed(c: Context, s: MmsDownloadPolicy.Source, token: String, timeout: Boolean = false): Boolean {
            val next = synchronized(leaseLock) {
                val current = read(c, s)?.takeIf { it.token == token } ?: return false
                if (timeout && token in completing) return false
                MmsDownloadPolicy.fail(current, System.currentTimeMillis()).also { write(c, s, it) }
            }
            val app = c.applicationContext
            Repo.get(app).scope.launch { Repo.get(app).ingestNotificationStub(s.id) }
            if (next.count in 1 until MmsDownloadPolicy.MAX_AUTO) {
                Handler(Looper.getMainLooper()).postDelayed({
                    Repo.get(app).scope.launch {
                        if (com.shomer.messages.util.Prefs.get(app).autoDownloadMms) startAutomatic(app, s.id)
                    }
                }, MmsDownloadPolicy.BACKOFF + 30)
            }
            return true
        }

        private fun start(c: Context, s: MmsDownloadPolicy.Source, automatic: Boolean): Boolean {
            if (!ownsSmsRole(c) || !hasExactLine(c, s.sim) || notification(c, s.id) != s) return false
            if (copies(c, s.sim, s.location, s.transaction).any { it.type == 132 }) {
                if (!automatic) Repo.get(c).scope.launch { recoverRow(c, s.id) }
                return true
            }
            val token = synchronized(leaseLock) {
                val previous = read(c, s)
                if (previous?.token in completing) return true
                val now = System.currentTimeMillis()
                when (MmsDownloadPolicy.decision(previous, now, automatic)) {
                    MmsDownloadPolicy.Decision.ACTIVE -> {
                        // A tap while this exact lease is in flight may silence
                        // that completion, but never a separate MMS in the chat.
                        if (!automatic && previous != null && !previous.manual &&
                            !write(c, s, previous.copy(manual = true))) return false
                        return true
                    }
                    MmsDownloadPolicy.Decision.SHOW_STUB -> return false
                    MmsDownloadPolicy.Decision.START -> Unit
                }
                val next = UUID.randomUUID().toString()
                if (!write(c, s, MmsDownloadPolicy.claim(previous, now, next, automatic))) return false
                next
            }
            val sm = runCatching { Sender.managerForOutgoing(c, s.sim) }.getOrNull() ?: run {
                failed(c, s, token); return false
            }
            return try {
                MmsPushReceiver().download(c, sm, s.location, s.transaction, s, token)
            } catch (_: Exception) {
                failed(c, s, token)
                false
            }
        }

        /**
         * Re-arm recent provider stubs when the process comes back. The provider is the durable queue;
         * only exact stored rows can resume, and all retries share the regular two-attempt lease.
         * This is a startup pass, not an always-running background service.
         */
        internal fun recoverInterruptedDownloads(context: Context) {
            val c = context.applicationContext
            val repo = Repo.get(c)
            repo.scope.launch {
                runCatching { MmsReadReceipts.pruneFiles(c) }
                if (!ownsSmsRole(c)) return@launch
                val after = System.currentTimeMillis() / 1000 - RECOVERY_WINDOW_SECONDS
                val rows = runCatching {
                    c.contentResolver.query(Telephony.Mms.CONTENT_URI, arrayOf("_id"),
                        "msg_box = 1 AND m_type = 130 AND date >= ?", arrayOf(after.toString()), "date DESC, _id DESC")
                        ?.use { cursor ->
                            buildList { while (size < MAX_RECOVERY_ROWS && cursor.moveToNext()) add(cursor.getLong(0)) }
                        }.orEmpty()
                }.getOrDefault(emptyList())
                for (id in rows) {
                    if (!ownsSmsRole(c)) break
                    try {
                        recoverRow(c, id)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // One bad provider row should not postpone the rest of the bounded pass.
                    }
                }
            }
        }

        private suspend fun recoverRow(c: Context, id: Long) {
            if (!ownsSmsRole(c)) return
            val repo = Repo.get(c)
            val source = notification(c, id)
            if (source == null || !hasExactLine(c, source.sim)) {
                repo.ingestNotificationStub(id)
                return
            }
            val state = synchronized(leaseLock) { read(c, source) }
            val results = copies(c, source.sim, source.location, source.transaction).filter { it.type == 132 }
            val completed = results.singleOrNull()
            if (results.size > 1) return
            if (completed != null) {
                // Use the recovered lease only for an unambiguous completed row.
                // Terminal ingestion still owns the idempotent notification claim.
                if (repo.notePersistedIncomingMms(rowUri(completed.id),
                    manualDownload = state?.token != null && state.manual) && removeVerifiedStub(c, source)) {
                    state?.token?.let { clear(c, source, it) }
                }
                return
            }
            if (state == null) {
                // No durable carrier handoff was established. Show a manual download instead of
                // treating every inbox row after a restart as permission to start a new download.
                repo.ingestNotificationStub(id)
                return
            }
            val auto = com.shomer.messages.util.Prefs.get(c).autoDownloadMms
            val wait = MmsDownloadPolicy.recoveryWait(state, System.currentTimeMillis(), auto)
            val activeToken = state.token
            if (wait == null || (!auto && activeToken == null)) {
                repo.ingestNotificationStub(id)
                return
            }
            if (wait == 0L) {
                if (activeToken != null) {
                    // Preserve a racing live callback. Otherwise retire only this exact expired attempt.
                    if (failed(c, source, activeToken, timeout = true)) {
                        File(c.cacheDir, "download.$activeToken.dat").delete()
                    }
                } else if (!startAutomatic(c, id)) {
                    repo.ingestNotificationStub(id)
                }
                return
            }
            val recoveryKey = key(source)
            if (!synchronized(leaseLock) { scheduledRecovery.add(recoveryKey) }) return
            Handler(Looper.getMainLooper()).postDelayed({
                synchronized(leaseLock) { scheduledRecovery.remove(recoveryKey) }
                repo.scope.launch {
                    if (!ownsSmsRole(c) || notification(c, id) != source) return@launch
                    // A backwards wall-clock jump cannot perpetually re-arm an obsolete token.
                    if (activeToken != null && synchronized(leaseLock) { read(c, source) == state }) {
                        if (failed(c, source, activeToken, timeout = true)) {
                            File(c.cacheDir, "download.$activeToken.dat").delete()
                        }
                    } else if (activeToken == null && synchronized(leaseLock) { read(c, source) == state } &&
                        com.shomer.messages.util.Prefs.get(c).autoDownloadMms) {
                        if (!startAutomatic(c, id)) repo.ingestNotificationStub(id)
                    } else if (!com.shomer.messages.util.Prefs.get(c).autoDownloadMms) {
                        repo.ingestNotificationStub(id)
                    }
                }
            }, wait + 25)
        }

        internal fun startAutomatic(c: Context, row: Long) =
            notification(c, row)?.let { start(c.applicationContext, it, true) } ?: false

        fun fetch(c: Context, row: Long?, stub: com.shomer.messages.data.MmsStub.Info): Boolean {
            if (!ownsSmsRole(c) || !hasExactLine(c, stub.subId)) return false
            val s = row?.let { notification(c, it) }?.takeIf {
                it.sim == stub.subId && it.location == stub.location && it.transaction == stub.transactionId
            } ?: return false
            return start(c.applicationContext, s, false)
        }
    }
}
