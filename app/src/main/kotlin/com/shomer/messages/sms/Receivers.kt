package com.shomer.messages.sms

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.provider.Telephony
import com.klinker.android.send_message.MmsReceivedReceiver
import com.shomer.messages.data.Repo
import com.shomer.messages.notify.NotificationHelper
import kotlinx.coroutines.launch
import java.io.File

// ============================== Incoming SMS ==============================

class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val um0 = context.getSystemService(android.os.UserManager::class.java)
        if (um0 != null && !um0.isUserUnlocked) return
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        // Reports without an app-issued part/attempt callback lack enough
        // identity to update a message safely. Do not ingest them as texts.
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
            ?.filterNot { runCatching { it.isStatusReportMessage }.getOrDefault(false) }
            ?: return
        if (messages.isEmpty()) return

        val address = messages[0].displayOriginatingAddress ?: return
        val body = messages.joinToString(separator = "") { it.messageBody ?: "" }
        val date = System.currentTimeMillis()
        // the service centre's time stamp in the SMS itself
        val sentAt = try { messages[0].timestampMillis } catch (_: Exception) { 0L }
        val subId = intent.getIntExtra("subscription", -1)

        val pending = goAsync()
        val repo = Repo.get(context)
        repo.scope.launch {
            try {
                val result = repo.receiveSms(address, body, date, subId, sentAt)
                if (result != null) {
                    val (msg, convo) = result
                    if (!msg.blockedByKeyword) {
                        NotificationHelper.notifyMessage(context, convo, msg)
                    }
                    repo.maybeAutoReply(convo, msg)
                }
            } finally {
                pending.finish()
            }
        }
    }
}

// ============================== Incoming MMS ==============================

/** The engine's PushReceiver downloads the MMS, persists it into the telephony
 *  provider and then hands off here (located via the MMS_RECEIVED taskAffinity). */
// Whether we send a delivery confirmation back when an incoming message
// requests one is governed by Prefs.respondToDeliveryRequests. The library's
// received-receiver performs the mandatory DOWNLOAD acknowledgment (needed to
// complete reception) unconditionally; that is separate from a delivery report
// to the sender. We honor the user's choice for the latter.
class MmsReceiver : MmsReceivedReceiver() {

    override fun isAddressBlocked(context: Context, address: String): Boolean {
        val blocked = Repo.get(context).isNumberBlocked(address)
        // this engine check runs BEFORE the message is persisted — a true here
        // makes the MMS vanish with no telephony row and, until now, no trace
        if (blocked) {
            com.shomer.messages.util.DiagLog.log(
                context, "mms-ingest", "engine dropped incoming pre-persist: sender blocked ($address)"
            )
        }
        return blocked
    }

    override fun onMessageReceived(context: Context, messageUri: Uri) {
        val repo = Repo.get(context)
        repo.scope.launch {
            val result = repo.ingestLatestMmsFromTelephony() ?: return@launch
            val (msg, convo) = result
            if (!msg.isMine && !msg.blockedByKeyword &&
                !com.shomer.messages.util.ManualDownloads
                    .shouldSilence(convo.id)
            ) {
                NotificationHelper.notifyMessage(context, convo, msg)
            }
            repo.maybeAutoReply(convo, msg)
        }
    }

    override fun onError(context: Context, error: String) {
        // download failed; the engine retries per carrier rules — but leave a
        // trace, this was a fully silent exit
        com.shomer.messages.util.DiagLog.log(
            context, "mms-ingest", "engine receive error: $error"
        )
    }
}

// ============================== MMS sent ==============================

private fun respName(code: Int): String = when (code) {
    128 -> "OK"
    129 -> "UNSPECIFIED ERROR"
    130 -> "SERVICE DENIED"
    131 -> "MESSAGE FORMAT CORRUPT"
    132 -> "SENDING ADDRESS UNRESOLVED"
    133 -> "MESSAGE NOT FOUND"
    134 -> "NETWORK PROBLEM"
    135 -> "CONTENT NOT ACCEPTED"
    136 -> "UNSUPPORTED MESSAGE"
    in 192..223 -> "TRANSIENT FAILURE ($code) — try again"
    in 224..255 -> "PERMANENT FAILURE ($code)"
    else -> "code $code"
}

class MmsSentReceiverImpl : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val manager = context.getSystemService(android.os.UserManager::class.java)
        if (manager != null && !manager.isUserUnlocked) return
        val messageId = intent.getLongExtra(Sender.EXTRA_MESSAGE_ID, -1)
        val token = intent.getStringExtra(Sender.EXTRA_ATTEMPT) ?: return
        val target = intent.getStringExtra(Sender.EXTRA_RECIPIENT) ?: return
        if (messageId <= 0) return
        val ok = resultCode == Activity.RESULT_OK
        val pending = goAsync()
        val repo = Repo.get(context)
        repo.scope.launch {
            try {
                val attempt = repo.lookupDispatch(messageId, target, token) ?: return@launch
                if (!attempt.isMms || attempt.sent != ".") return@launch
                val provider = attempt.providerId?.let {
                    android.content.ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, it)
                }
                val confirmation = if (ok) runCatching {
                    intent.getByteArrayExtra(android.telephony.SmsManager.EXTRA_MMS_DATA)
                        ?.takeIf { it.size <= 65_536 }
                        ?.let { com.google.android.mms.pdu_alt.PduParser(it, true).parse() }
                        as? com.google.android.mms.pdu_alt.SendConf
                }.getOrNull() else null
                val verdict = confirmation?.responseStatus
                val alreadySent = if (!ok && provider != null) runCatching {
                    context.contentResolver.query(provider, arrayOf(Telephony.Mms.MESSAGE_BOX),
                        null, null, null)?.use { it.moveToFirst() && it.getInt(0) == Telephony.Mms.MESSAGE_BOX_SENT } == true
                }.getOrDefault(false) else false
                val sent = (ok || alreadySent) && (verdict == null || verdict == 128)

                if (provider != null) runCatching {
                    val values = ContentValues().apply {
                        put(Telephony.Mms.MESSAGE_BOX, if (sent) Telephony.Mms.MESSAGE_BOX_SENT else 5)
                        if (verdict != null) put(Telephony.Mms.RESPONSE_STATUS, verdict)
                        if (sent) confirmation?.messageId?.let { String(it) }
                            ?.takeIf { it.isNotBlank() }?.let { put(Telephony.Mms.MESSAGE_ID, it) }
                    }
                    context.contentResolver.update(provider, values, null, null)
                }
                attempt.stagedFile?.takeIf { it.matches(Regex("send\\.[0-9a-f-]{36}\\.dat")) }
                    ?.let { name ->
                        runCatching {
                            val file = File(context.cacheDir, name).canonicalFile
                            if (file.parentFile == context.cacheDir.canonicalFile) file.delete()
                        }
                    }
                if (verdict != null && verdict != 128) {
                    val stamp = java.text.SimpleDateFormat(
                        "MM-dd HH:mm", java.util.Locale.US
                    ).format(java.util.Date())
                    repo.db.messages().appendDeliveryDebug(messageId,
                        "[$stamp] carrier rejected: ${respName(verdict)} (resp=$verdict)\n")
                }
                repo.onDispatchResult(messageId, target, token, 0, sent)
            } finally {
                pending.finish()
            }
        }
    }
}

// ============================== SMS status ==============================

class SmsSentStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ok = resultCode == Activity.RESULT_OK
        val messageId = intent.getLongExtra(Sender.EXTRA_MESSAGE_ID, -1L)
        val recipient = intent.getStringExtra(Sender.EXTRA_RECIPIENT) ?: ""
        val token = intent.getStringExtra(Sender.EXTRA_ATTEMPT) ?: return
        val part = intent.getIntExtra(Sender.EXTRA_PART, -1)
        if (messageId <= 0 || part < 0) return
        val pending = goAsync()
        val repo = Repo.get(context)
        repo.scope.launch {
            try {
                repo.onDispatchResult(messageId, recipient, token, part, ok)
            } finally {
                pending.finish()
            }
        }
    }
}

class SmsDeliveredStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // the delivery result lives in the status-report PDU, not the resultCode:
        // the broadcast fires when the REPORT arrives, even if the report says
        // the message failed — and some phones never set resultCode at all
        var tpStatus = -1 // -1 = no PDU came with the broadcast
        val ok = try {
            val pdu = intent.getByteArrayExtra("pdu")
            if (pdu != null) {
                val format = intent.getStringExtra("format")
                val sms = if (format != null)
                    android.telephony.SmsMessage.createFromPdu(pdu, format)
                else @Suppress("DEPRECATION") android.telephony.SmsMessage.createFromPdu(pdu)
                // TP-Status: 0 = delivered; 32+ = temporary/permanent failures
                tpStatus = sms?.status ?: -1
                if (tpStatus >= 0) tpStatus == 0 else resultCode == Activity.RESULT_OK
            } else {
                resultCode == Activity.RESULT_OK
            }
        } catch (_: Exception) {
            resultCode == Activity.RESULT_OK
        }
        val messageId = intent.getLongExtra(Sender.EXTRA_MESSAGE_ID, -1L)
        val recipient = intent.getStringExtra(Sender.EXTRA_RECIPIENT) ?: ""
        val token = intent.getStringExtra(Sender.EXTRA_ATTEMPT) ?: return
        val part = intent.getIntExtra(Sender.EXTRA_PART, -1)
        if (messageId <= 0 || part < 0) return
        val pending = goAsync()
        val repo = Repo.get(context)
        repo.scope.launch {
            try {
                repo.onDispatchResult(messageId, recipient, token, part, ok, delivery = true)
            } finally {
                pending.finish()
            }
        }
    }
}

// ============================== Scheduled / boot ==============================

class ScheduledSendReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val messageId = intent.getLongExtra("message_id", -1L)
        if (messageId <= 0) return
        val pending = goAsync()
        val repo = Repo.get(context)
        repo.scope.launch {
            try {
                repo.fireScheduled(messageId)
            } finally {
                pending.finish()
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            Repo.get(context).rescheduleAllAlarms()
            com.shomer.messages.util.Reminders.rescheduleAll(context)
            // some phones silently drop the default-SMS role across reboots;
            // if the user HAD made us default and we lost it, say so
            try {
                val prefs = com.shomer.messages.util.Prefs.get(context)
                val current = android.provider.Telephony.Sms.getDefaultSmsPackage(context)
                if (prefs.wasDefaultSms && current != context.packageName) {
                    com.shomer.messages.notify.NotificationHelper
                        .notifyDefaultLost(context)
                }
            } catch (_: Exception) {}
        }
    }
}

// ============================== Respond via message ==============================

class HeadlessSmsSendService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val um0 = getSystemService(android.os.UserManager::class.java)
        if (um0 != null && !um0.isUserUnlocked) return START_NOT_STICKY
        if (intent?.action == "android.intent.action.RESPOND_VIA_MESSAGE") {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            val recipients = intent.data?.schemeSpecificPart?.split(";", ",")
                ?.map { it.trim() }?.filter { it.isNotBlank() }
            if (!text.isNullOrBlank() && !recipients.isNullOrEmpty()) {
                val repo = Repo.get(this)
                repo.scope.launch {
                    val convo = repo.getOrCreateConversation(recipients)
                    repo.sendText(convo.id, text)
                }
            }
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }
}
