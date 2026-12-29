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
import com.shomer.messages.data.IncomingEvent
import com.shomer.messages.data.MmsStub
import com.shomer.messages.data.MmsTransferState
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
        val app = context.applicationContext
        Repo.get(app).scope.launch {
            try {
                IncomingQueue.admit(app, IncomingEvent(eventKey = UUID.randomUUID().toString(),
                    kind = IncomingQueue.WAP, subId = subId, payload = data))
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (e: Exception) {
                // If private admission is unavailable, preserve the phone
                // provider delivery path rather than silently drop the push.
                if (com.shomer.messages.data.DatabaseRecovery.isOpenError(e)) handle(app, data, subId)
                else DiagLog.log(app, "mms-push", "admission failed")
            } finally { pending.finish() }
        }
    }

    internal suspend fun handle(context: Context, data: ByteArray, subId: Int) {
        if (!ownsSmsRole(context)) error("SMS role unavailable")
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
                    val matches = if (subId >= 0) verifiedCopies(context, subId, location, transaction)
                        ?: error("provider unavailable") else emptyList()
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
                // Publish a stable local placeholder before the carrier is invoked.
                val auto = sameLine && com.shomer.messages.util.Prefs.get(context).autoDownloadMms
                Repo.get(context).ingestNotificationStub(id, notify = !auto)
                if (auto) startAutomatic(context, id)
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
        context: Context, sm: SmsManager?, location: String,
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
            val fake = IncomingCarrierHooks.current()
            if (fake != null) fake.download(context, source.sim, location, contentUri, overrides, pi)
            else requireNotNull(sm).downloadMultimediaMessage(context, location, contentUri, overrides, pi)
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
            Repo.get(app).scope.launch {
                try {
                    val exact = try {
                        verifiedNotification(app, id)
                    } catch (_: Exception) {
                        // The immutable callback still needs the exact durable
                        // transfer identity and current token during outage.
                        Repo.get(app).db.incomingEvents().transfersBySource(id).singleOrNull {
                            it.subId == subId && it.address == location && it.body == transaction
                        }?.let { MmsDownloadPolicy.Source(id, subId, location, transaction, it.receivedDate) }
                    }?.takeIf {
                        it.sim == subId && it.location == location && it.transaction == transaction
                    } ?: return@launch
                    synchronized(leaseLock) {
                        if (read(app, exact)?.token != token) return@launch
                        queuedCompletion.add(token)
                    }
                    try {
                        // Cache output is carrier-owned until its callback;
                        // then move the exact token file to credential storage.
                        if (ok && file.isFile) {
                            val staged = completionFile(app, token)
                            if (!staged.isFile && !file.renameTo(staged))
                                error("cannot stage received payload")
                        }
                        IncomingQueue.admit(app, IncomingEvent(eventKey = "result:$token",
                            kind = IncomingQueue.RESULT, address = location, body = transaction,
                            subId = subId, providerId = id, digest = token, receivedDate = exact.date,
                            localMessageId = Repo.get(app).db.incomingEvents().byKey("transfer:${key(exact)}")?.localMessageId,
                            sentDate = if (ok) 1 else 0), receivedAt)
                    } catch (e: Exception) {
                        synchronized(leaseLock) { queuedCompletion.remove(token) }
                        throw e
                    }
                } finally { pending.finish() }
            }
        }

        internal suspend fun complete(app: Context, event: IncomingEvent, receivedAt: Long?) {
            val token = event.digest?.takeIf(::isToken) ?: return
            val id = event.providerId ?: return
            val subId = event.subId
            val location = event.address
            val transaction = event.body
            val ok = event.sentDate == 1L
            val file = completionFile(app, token)
            val repo = Repo.get(app)
            var source: MmsDownloadPolicy.Source? = null
            var done = false
            var preserve = false
                try {
                    val exact = try { verifiedNotification(app, id) }
                    catch (e: Exception) { preserve = true; throw e }
                    if (exact == null) {
                        // Source vanished. If a previously recorded exact
                        // callback target still needs deletion, don't release
                        // observer suppression until that guarded cleanup.
                        if (!stubStillIntended(app, event) && event.targetProviderId != null) {
                            val origin = MmsDownloadPolicy.Source(id, subId, location, transaction, event.receivedDate)
                            if (!discardExactPayload(app, event.targetProviderId, origin)) {
                                preserve = true
                                error("deleted placeholder cleanup unavailable")
                            }
                        }
                        return
                    }
                    if (exact.sim != subId || exact.location != location || exact.transaction != transaction ||
                        exact.date != event.receivedDate) return
                    val attempt = beginCompletion(app, exact, token) ?: return
                    source = exact
                    if (!stubStillIntended(app, event)) {
                        val journalTarget = repo.db.incomingEvents().byId(event.id)?.targetProviderId
                        if (journalTarget != null && !discardExactPayload(app, journalTarget, exact)) {
                            preserve = true
                            error("deleted placeholder payload still pending cleanup")
                        }
                        done = true
                        clear(app, exact, token)
                        return
                    }
                    publishState(app, exact, MmsTransferState.PROCESSING)
                    val paired = verifiedCopies(app, subId, location, transaction)
                        ?: run { preserve = true; error("provider unavailable") }
                    val oldPayloads = paired.filter { it.type == 132 }
                    if (oldPayloads.size > 1) {
                        preserve = true
                        error("ambiguous payload")
                    }
                    if (oldPayloads.size == 1) {
                        // Process death after provider commit: finish exactly
                        // this stored payload without repeating carrier ACK or
                        // reconstructing live auto-reply authority.
                        done = true
                        val target = rowUri(oldPayloads.single().id)
                        if (repo.notePersistedIncomingMms(target, manualDownload = attempt.manual,
                                exactStubLocalId = event.localMessageId) && removeVerifiedStub(app, exact)) clear(app, exact, token)
                        return
                    }
                    val size = file.length()
                    if (!ok || !file.isFile || size !in 1L..(16L * 1024 * 1024)) return
                    val config = MmsConfig.Overridden(MmsConfig(app, subId), null)
                    val bytes = ByteArray(size.toInt())
                    java.io.DataInputStream(file.inputStream()).use { it.readFully(bytes) }
                    val pdu = PduParser(bytes, config.supportMmsContentDisposition).parse() as? RetrieveConf
                        ?: return
                    if (pdu.retrieveStatus != 0 && pdu.retrieveStatus != PduHeaders.RETRIEVE_STATUS_OK) return
                    val from = pdu.from?.string
                    if (from != null && repo.isNumberBlocked(from)) {
                        done = removeVerifiedStub(app, exact)
                        if (done) clear(app, exact, token)
                        return
                    }
                    // Journal the provider handoff before invoking PduPersister.
                    // A callback replay must not blindly persist a second copy.
                    val dao = repo.db.incomingEvents()
                    val current = dao.byId(event.id) ?: return
                    if (notification(app, id) != exact || !ownsSmsRole(app)) return
                    val numeric: Long
                    val owned: ProviderMessageIdentity.Snapshot
                    if (current.providerStarted) {
                        val previous = current.targetProviderId
                        val fingerprint = current.payload?.toString(Charsets.UTF_8)
                        val prior = previous?.let { ProviderMessageIdentity.read(app, true, it) }
                            ?.takeIf { it.fingerprint == fingerprint && it.isIncoming &&
                                it.cells["m_type"] == "132" }
                        if (prior == null) {
                            // Provider may have committed before returning its id.
                            // Keep the accepted PDU and durable journal; never
                            // guess a replacement or duplicate a provider write.
                            preserve = true
                            publishState(app, exact, MmsTransferState.RETRY)
                            error("provider handoff uncertain")
                        }
                        numeric = prior.id
                        owned = prior
                    } else {
                        if (dao.beginProvider(event.id) != 1) { preserve = true; error("claim changed") }
                        preserve = true
                        persistingSim = subId
                        numeric = PduPersister.getPduPersister(app)
                            .persist(pdu, Telephony.Mms.Inbox.CONTENT_URI, true, true, null, subId)
                            ?.lastPathSegment?.toLongOrNull()?.takeIf { it > 0 && it != id }
                            ?: error("payload insert unavailable")
                        owned = ProviderMessageIdentity.read(app, true, numeric)?.takeIf {
                            it.isIncoming && it.cells["m_type"] == "132"
                        } ?: error("payload identity unavailable")
                        dao.rememberTarget(event.id, numeric, owned.fingerprint.toByteArray(Charsets.UTF_8))
                    }
                    val target = rowUri(numeric)
                    val metadata = ContentValues().apply {
                        put("date", System.currentTimeMillis() / 1000)
                        if (pdu.date > 0) put("date_sent", pdu.date)
                        put("ct_l", exact.location); put("tr_id", exact.transaction); put("sub_id", exact.sim)
                        put("read", 0); put("seen", 0)
                    }
                    // Exact returned provider row, not bare numeric id.
                    val (guard, arguments) = owned.guard()
                    if (app.contentResolver.update(target, metadata, guard, arguments) != 1 ||
                        verifiedCopies(app, subId, location, transaction)?.none { it.id == numeric && it.type == 132 } != false
                    ) { preserve = true; error("payload verification unavailable") }
                    preserve = false
                    done = true
                    if (!stubStillIntended(app, event)) {
                        if (!discardExactPayload(app, numeric, exact)) {
                            preserve = true
                            error("deleted placeholder payload still pending cleanup")
                        }
                        clear(app, exact, token)
                        return
                    }
                    if (transaction.isNotBlank()) sendRetrievedNotifyResp(app, transaction, subId)
                    // Only this authenticated carrier callback may suppress the
                    // alert for the exact row it just persisted. Keep the stub
                    // and its lease recoverable until ingestion has run.
                    if (repo.notePersistedIncomingMms(target,
                        manualDownload = synchronized(leaseLock) {
                            MmsDownloadPolicy.matchesManualResult(read(app, exact) ?: attempt, token)
                        },
                        expectedParts = pdu.body?.partsNum ?: 0, newArrival = true,
                        liveReceivedAt = receivedAt, exactStubLocalId = event.localMessageId) && removeVerifiedStub(app, exact)) {
                        clear(app, exact, token)
                    } else if (!stubStillIntended(app, event)) {
                        if (!discardExactPayload(app, numeric, exact)) {
                            preserve = true
                            error("deleted placeholder payload still pending cleanup")
                        }
                        clear(app, exact, token)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    preserve = true
                    throw e
                } catch (e: Exception) {
                    DiagLog.log(app, "mms-push", "download persistence failed: ${e.javaClass.simpleName}")
                    if (preserve) throw e
                } finally {
                    persistingSim = -1
                    synchronized(leaseLock) { queuedCompletion.remove(token) }
                    val owner = source != null
                    val anotherHandlerOwnsFile = synchronized(leaseLock) {
                        if (owner) { completing.remove(token); false } else token in completing
                    }
                    if (!done && owner && !preserve) source?.let { failed(app, it, token) }
                    if (!anotherHandlerOwnsFile && !preserve) file.delete()
                    IncomingQueue.kick(app)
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
                val fake = IncomingCarrierHooks.current()
                if (fake != null) fake.acknowledge(context, subId, uri)
                else Sender.managerForOutgoing(context, subId)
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
        private val queuedCompletion = HashSet<String>()
        private val elapsedDeadlines = HashMap<String, Long>()

        /** A wall-clock correction cannot keep an old carrier slot occupied
         * indefinitely; during this process use a bounded monotonic deadline. */
        private fun active(token: String, until: Long, now: Long): Boolean {
            if (token in completing || token in queuedCompletion) return true
            val elapsed = android.os.SystemClock.elapsedRealtime()
            val deadline = elapsedDeadlines.getOrPut(token) {
                elapsed + (until - now).coerceIn(0, MmsDownloadPolicy.TIMEOUT)
            }
            return elapsed < deadline
        }
        @Volatile private var persistingSim = -1

        internal suspend fun deferObserverPayload(c: Context, row: ProviderMessageIdentity.Snapshot): Boolean {
            if (!row.isIncoming || row.cells["m_type"] != "132") return false
            if (persistingSim >= 0 && persistingSim == row.line) return true
            return Repo.get(c).db.incomingEvents().completionByProvider(row.id).any {
                it.payload?.toString(Charsets.UTF_8) == row.fingerprint ||
                    (it.subId == row.line && it.address == row.cells["ct_l"] &&
                        it.body == row.cells["tr_id"].orEmpty())
            }
        }

        private suspend fun stubStillIntended(c: Context, event: IncomingEvent): Boolean {
            val localId = event.localMessageId ?: return true
            val local = Repo.get(c).db.messages().byId(localId) ?: return false
            val targetId = Repo.get(c).db.incomingEvents().byId(event.id)?.targetProviderId
            return local.deletedAt == null && !local.isMine &&
                (MmsStub.isStub(local.body) || (targetId != null && local.telephonyId == targetId))
        }

        private fun discardExactPayload(c: Context, id: Long, source: MmsDownloadPolicy.Source): Boolean {
            val snapshot = ProviderMessageIdentity.read(c, true, id)?.takeIf {
                it.isIncoming && it.cells["m_type"] == "132" && it.line == source.sim &&
                    it.cells["ct_l"] == source.location && it.cells["tr_id"].orEmpty() == source.transaction
            } ?: return false
            val (guard, arguments) = snapshot.guard()
            return runCatching { c.contentResolver.delete(rowUri(id), guard, arguments) == 1 }.getOrDefault(false)
        }
                private const val RECOVERY_WINDOW_SECONDS = 48 * 60 * 60L
        private const val MAX_RECOVERY_ROWS = 64

        private fun ownsSmsRole(c: Context): Boolean = runCatching {
            Telephony.Sms.getDefaultSmsPackage(c) == c.packageName
        }.getOrDefault(false)

        private fun hasExactLine(c: Context, sim: Int): Boolean {
            if (sim < 0) return false
            IncomingCarrierHooks.current()?.let { return it.hasLine(sim) }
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

        private fun completionFile(c: Context, token: String): File {
            require(isToken(token))
            val dir = File(c.filesDir, "incoming-mms").apply { mkdirs() }
            return File(dir, "download.$token.dat")
        }

        private fun rowUri(id: Long) = ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, id)

        internal fun copies(context: Context, sim: Int, location: String?, tx: String?): List<Copy> =
            verifiedCopies(context, sim, location, tx).orEmpty()

        private fun verifiedCopies(context: Context, sim: Int, location: String?, tx: String?): List<Copy>? {
            if (sim < 0 || location.isNullOrBlank()) return null
            return runCatching {
                context.contentResolver.query(Telephony.Mms.CONTENT_URI, arrayOf("_id", "m_type"),
                    "msg_box = 1 AND sub_id = ? AND ct_l = ? AND COALESCE(tr_id,'') = ? AND " +
                        "(m_type = 130 OR (m_type = 132 AND COALESCE(retr_st,0) IN (0,128)))",
                    arrayOf(sim.toString(), location, tx.orEmpty()), "_id ASC")
                    ?.use { c -> buildList { while (c.moveToNext()) add(Copy(c.getLong(0), c.getInt(1))) } }
            }.getOrNull()
        }

        private fun notification(context: Context, id: Long): MmsDownloadPolicy.Source? =
            runCatching { verifiedNotification(context, id) }.getOrNull()

        // A successful empty cursor proves absence; an unavailable provider
        // proves nothing. Durable work must not disappear on a transient read.
        private fun verifiedNotification(context: Context, id: Long): MmsDownloadPolicy.Source? {
            val cursor = context.contentResolver.query(rowUri(id),
                arrayOf("sub_id", "ct_l", "tr_id", "date", "m_type", "msg_box"),
                null, null, null) ?: error("provider unavailable")
            return cursor.use { c ->
                if (!c.moveToFirst() || c.isNull(0) || c.getInt(0) < 0 ||
                    c.getInt(4) != 130 || c.getInt(5) != Telephony.Mms.MESSAGE_BOX_INBOX) return@use null
                val location = c.getString(1)?.takeIf { it.isNotBlank() } ?: return@use null
                val sim = c.getInt(0)
                val transaction = c.getString(2).orEmpty()
                val pushedSim = prefs(context).getInt(lineKey(id, location, transaction), sim)
                if (pushedSim != sim) return@use null
                MmsDownloadPolicy.Source(id, sim, location, transaction, c.getLong(3))
            }
        }

        private suspend fun publishState(c: Context, source: MmsDownloadPolicy.Source, state: Int) {
            if (notification(c, source.id) != source) return
            val stamp = ProviderMessageIdentity.read(c, true, source.id)?.takeIf {
                it.isIncoming && it.cells["m_type"] == "130" && it.line == source.sim &&
                    it.cells["date"]?.toLongOrNull() == source.date &&
                    it.cells["ct_l"] == source.location && it.cells["tr_id"].orEmpty() == source.transaction
            } ?: return
            Repo.get(c).publishIncomingMmsState(source.id, stamp.fingerprint, state)
        }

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

        private fun write(c: Context, s: MmsDownloadPolicy.Source, state: MmsDownloadPolicy.State): Boolean {
            val old = read(c, s)
            val edit = prefs(c).edit().putString(key(s),
                "${state.count}|${state.token.orEmpty()}|${state.until}|${if (state.manual) "manual" else "auto"}")
            if (old?.token != null && old.token != state.token) edit.remove("active-${old.token}")
            state.token?.let { edit.putString("active-$it", "${s.sim}|${state.until}") }
            if (!edit.commit()) return false
            if (old?.token != null && old.token != state.token) elapsedDeadlines.remove(old.token)
            if (state.token != null && state.token != old?.token)
                elapsedDeadlines[state.token] = android.os.SystemClock.elapsedRealtime() + MmsDownloadPolicy.TIMEOUT
            return true
        }

        /** An exact persisted reservation, including previous-process leases. */
        private fun slotAvailable(c: Context, source: MmsDownloadPolicy.Source, now: Long): Boolean {
            val activeLines = ArrayList<Int>(MmsDownloadPolicy.MAX_ACTIVE)
            for ((key, value) in prefs(c).all) {
                if (!key.startsWith("active-")) continue
                val fields = (value as? String)?.split('|') ?: continue
                val sim = fields.getOrNull(0)?.toIntOrNull() ?: continue
                val until = fields.getOrNull(1)?.toLongOrNull() ?: continue
                val token = key.removePrefix("active-")
                if (!active(token, until, now)) continue
                activeLines.add(sim)
            }
            return MmsDownloadPolicy.hasCapacity(source.sim, activeLines)
        }

        private fun beginCompletion(c: Context, s: MmsDownloadPolicy.Source, token: String): MmsDownloadPolicy.State? =
            synchronized(leaseLock) { read(c, s)?.takeIf { it.token == token && completing.add(token) } }

        private fun clear(c: Context, s: MmsDownloadPolicy.Source, token: String) =
            synchronized(leaseLock) {
                if (read(c, s)?.token == token && prefs(c).edit().remove(key(s))
                    .remove("active-$token").commit()) elapsedDeadlines.remove(token)
            }

        private fun failed(c: Context, s: MmsDownloadPolicy.Source, token: String, timeout: Boolean = false): Boolean {
            val next = synchronized(leaseLock) {
                val current = read(c, s)?.takeIf { it.token == token } ?: return false
                if (timeout && (token in completing || token in queuedCompletion)) return false
                MmsDownloadPolicy.fail(current, System.currentTimeMillis()).also { if (!write(c, s, it)) return false }
            }
            val app = c.applicationContext
            Repo.get(app).scope.launch {
                publishState(app, s, if (!next.manual && next.count in 1 until MmsDownloadPolicy.MAX_AUTO)
                    MmsTransferState.QUEUED else MmsTransferState.RETRY)
                IncomingQueue.kick(app)
            }
            return true
        }

        private fun start(c: Context, s: MmsDownloadPolicy.Source, automatic: Boolean): Boolean {
            if (!ownsSmsRole(c) || !hasExactLine(c, s.sim) || notification(c, s.id) != s) return false
            val copies = verifiedCopies(c, s.sim, s.location, s.transaction) ?: return false
            if (copies.any { it.type == 132 }) {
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
                if (!slotAvailable(c, s, now)) return false
                val next = UUID.randomUUID().toString()
                if (!write(c, s, MmsDownloadPolicy.claim(previous, now, next, automatic))) return false
                next
            }
            val sm = if (IncomingCarrierHooks.current() != null) null else
                runCatching { Sender.managerForOutgoing(c, s.sim) }.getOrNull() ?: run {
                    failed(c, s, token); return false
                }
            Repo.get(c).scope.launch { publishState(c, s, MmsTransferState.DOWNLOADING) }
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
            IncomingQueue.kick(c)
            repo.scope.launch {
                runCatching { MmsReadReceipts.pruneFiles(c) }
                if (!ownsSmsRole(c)) return@launch
                val after = System.currentTimeMillis() / 1000 - RECOVERY_WINDOW_SECONDS
                var beforeId = Long.MAX_VALUE
                while (ownsSmsRole(c)) {
                    val rows = runCatching {
                        c.contentResolver.query(Telephony.Mms.CONTENT_URI, arrayOf("_id"),
                            "msg_box = 1 AND m_type = 130 AND date >= ? AND _id < ?",
                            arrayOf(after.toString(), beforeId.toString()), "_id DESC")
                            ?.use { cursor ->
                                buildList { while (size < MAX_RECOVERY_ROWS && cursor.moveToNext()) add(cursor.getLong(0)) }
                            }.orEmpty()
                    }.getOrDefault(emptyList())
                    if (rows.isEmpty()) break
                    beforeId = rows.last()
                    for (id in rows) {
                        if (!ownsSmsRole(c)) break
                        try { recoverRow(c, id) }
                        catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                        catch (_: Exception) { }
                    }
                    if (rows.size < MAX_RECOVERY_ROWS) break
                    kotlinx.coroutines.yield()
                }
            }
        }

        private suspend fun recoverRow(c: Context, id: Long) {
            if (!ownsSmsRole(c)) return
            val repo = Repo.get(c)
            val source = notification(c, id)
            if (source == null || !hasExactLine(c, source.sim)) {
                repo.ingestNotificationStub(id, notify = false)
                return
            }
            val state = synchronized(leaseLock) { read(c, source) }
            if (state?.token?.let { repo.db.incomingEvents().byKey("result:$it") } != null) return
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
                repo.ingestNotificationStub(id, notify = false)
                return
            }
            val auto = com.shomer.messages.util.Prefs.get(c).autoDownloadMms
            if (state.token != null || (auto && !state.manual && state.count < MmsDownloadPolicy.MAX_AUTO)) {
                // Persist the old lease as work before any attempt can resume.
                // Do not restart unrelated restored messages.
                queueTransfer(c, source, state.manual)
            } else repo.ingestNotificationStub(id, notify = false)
        }

        internal suspend fun completeQueuedResult(c: Context, row: IncomingEvent, liveAt: Long?) =
            DownloadResultReceiver().complete(c, row, liveAt)

        private suspend fun queueTransfer(c: Context, s: MmsDownloadPolicy.Source, manual: Boolean): Boolean {
            if (!ownsSmsRole(c) || notification(c, s.id) != s) return false
            val key = "transfer:${key(s)}"
            val dao = Repo.get(c).db.incomingEvents()
            val stamp = ProviderMessageIdentity.read(c, true, s.id)
            val localId = Repo.get(c).db.messages().providerCandidates(s.id, true).singleOrNull {
                stamp != null && it.providerFingerprint == stamp.fingerprint && MmsStub.isStub(it.body)
            }?.id
            val row = IncomingEvent(eventKey = key, kind = IncomingQueue.TRANSFER,
                providerId = s.id, localMessageId = localId, subId = s.sim, receivedDate = s.date,
                address = s.location, body = s.transaction, sentDate = if (manual) 1 else 0)
            IncomingQueue.admit(c, row)
            if (manual) {
                dao.makeManual(key)
                val alreadyHanded = synchronized(leaseLock) {
                    val previous = read(c, s)
                    val token = previous?.token
                    if (previous != null && token != null &&
                        active(token, previous.until, System.currentTimeMillis())) {
                        previous.manual || write(c, s, previous.copy(manual = true))
                    } else false
                }
                if (alreadyHanded) dao.byKey(key)?.let { dao.beginProvider(it.id) }
            }
            val active = synchronized(leaseLock) { read(c, s)?.token != null }
            if (!active) publishState(c, s, if (hasExactLine(c, s.sim))
                MmsTransferState.QUEUED else MmsTransferState.WAIT_SIM)
            IncomingQueue.kick(c)
            return true
        }

        internal suspend fun processQueuedTransfer(c: Context, row: IncomingEvent): Boolean {
            val id = row.providerId ?: return true
            val source = verifiedNotification(c, id)?.takeIf {
                it.sim == row.subId && it.date == row.receivedDate &&
                    it.location == row.address && it.transaction == row.body && row.eventKey == "transfer:${key(it)}"
            } ?: return true
            val repo = Repo.get(c)
            if (!stubStillIntended(c, row)) return true
            if (!hasExactLine(c, source.sim)) {
                publishState(c, source, MmsTransferState.WAIT_SIM)
                return false
            }
            val latest = repo.db.incomingEvents().byId(row.id) ?: return true
            val manual = latest.sentDate == 1L
            val state = synchronized(leaseLock) { read(c, source) }
            if (state?.token?.let { repo.db.incomingEvents().byKey("result:$it") } != null) return false
            val completed = verifiedCopies(c, source.sim, source.location, source.transaction)
                ?.filter { it.type == 132 } ?: return false
            if (completed.isNotEmpty()) {
                recoverRow(c, id)
                return notification(c, id) != source
            }
            if (state?.token != null) {
                val durableFile = completionFile(c, state.token)
                if (repo.db.incomingEvents().byKey("result:${state.token}") == null && durableFile.isFile) {
                    // Staging preceded callback journal commit. The file can
                    // exist only after the authenticated exact callback.
                    IncomingQueue.admit(c, IncomingEvent(eventKey = "result:${state.token}",
                        kind = IncomingQueue.RESULT, address = source.location, body = source.transaction,
                        subId = source.sim, providerId = source.id, digest = state.token, receivedDate = source.date,
                        localMessageId = row.localMessageId, sentDate = 1))
                    return false
                }
                if (repo.db.incomingEvents().byKey("result:${state.token}") != null ||
                    synchronized(leaseLock) { active(state.token, state.until, System.currentTimeMillis()) }) return false
                if (failed(c, source, state.token, timeout = true))
                    File(c.cacheDir, "download.${state.token}.dat").delete()
                // A manual attempt is not an indefinitely repeating authorization.
                if (state.manual) return true
                return false
            }
            if (manual && latest.providerStarted) {
                publishState(c, source, MmsTransferState.RETRY)
                return true
            }
            if (!manual && (!com.shomer.messages.util.Prefs.get(c).autoDownloadMms ||
                    (state?.count ?: 0) >= MmsDownloadPolicy.MAX_AUTO)) {
                publishState(c, source, MmsTransferState.RETRY)
                return true
            }
            if (!manual && state != null && (state.until - System.currentTimeMillis()) in 1..MmsDownloadPolicy.BACKOFF) return false
            // Only mark a manual queue as consumed after the exact carrier
            // lease was claimed; a busy slot cannot consume a user tap.
            start(c, source, automatic = !manual)
            if (manual && synchronized(leaseLock) { read(c, source)?.manual == true &&
                    (read(c, source)?.token != null || read(c, source) != state) })
                repo.db.incomingEvents().beginProvider(row.id)
            return false
        }

        internal suspend fun startAutomatic(c: Context, row: Long) =
            notification(c, row)?.let { queueTransfer(c.applicationContext, it, false) } ?: false

        suspend fun fetch(c: Context, row: Long?, fingerprint: String?): Boolean {
            if (row == null || !ownsSmsRole(c)) return false
            val native = ProviderMessageIdentity.read(c, true, row) ?: return false
            val source = notification(c, native.id) ?: return false
            if (fingerprint != null) {
                if (native.fingerprint != fingerprint) return false
            } else {
                // A pre-fingerprint installation can still retrieve its old
                // marker only with exact stored SIM/location/transaction/date.
                val db = Repo.get(c).db
                val legacy = db.messages().providerCandidates(row, true).singleOrNull {
                    !it.isMine && it.deletedAt == null && MmsStub.isStub(it.body) && it.providerFingerprint == null
                } ?: return false
                val decoded = MmsStub.decode(db.legacyMmsStubs().originalBody(legacy.id) ?: legacy.body)
                    ?: return false
                if (decoded.subId != source.sim || decoded.location != source.location ||
                    decoded.transactionId != source.transaction || legacy.date / 1000 != source.date) return false
            }
            return queueTransfer(c.applicationContext, source, true)
        }

        // Compatibility for callers while migrating the legacy marker body.
        suspend fun fetch(c: Context, row: Long?, stub: MmsStub.Info): Boolean {
            val source = row?.let { notification(c, it) }?.takeIf {
                it.sim == stub.subId && it.location == stub.location && it.transaction == stub.transactionId
            } ?: return false
            return queueTransfer(c.applicationContext, source, true)
        }
    }
}
