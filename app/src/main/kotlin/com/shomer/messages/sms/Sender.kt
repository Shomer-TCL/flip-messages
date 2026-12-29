package com.shomer.messages.sms

import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import android.telephony.PhoneNumberUtils
import android.telephony.SubscriptionManager
import com.shomer.messages.data.MsgStatus
import com.shomer.messages.data.OutgoingLinePolicy
import com.shomer.messages.R
import com.shomer.messages.data.Repo
import com.shomer.messages.util.Prefs
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File

object Sender {
    private val ordinarySmsSlots = Semaphore(2)

    const val EXTRA_MESSAGE_ID = "dsms_message_id"
    const val EXTRA_RECIPIENT = "dsms_recipient"
    const val EXTRA_ATTEMPT = "dsms_attempt"
    const val EXTRA_PART = "dsms_part"

    private fun piFlags(mutable: Boolean): Int = (if (mutable) 0 else PendingIntent.FLAG_ONE_SHOT) or
        (if (mutable && Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE
        else if (!mutable) PendingIntent.FLAG_IMMUTABLE else 0)

    internal fun hasOutgoingRole(context: Context): Boolean = runCatching {
        Telephony.Sms.getDefaultSmsPackage(context) == context.packageName &&
            context.checkSelfPermission(android.Manifest.permission.SEND_SMS) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    @Suppress("MissingPermission")
    private fun activeSubscriptions(context: Context): List<android.telephony.SubscriptionInfo> =
        runCatching {
            context.getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList.orEmpty()
        }.getOrDefault(emptyList())

    internal fun watchableSubscriptions(context: Context): Set<Int> =
        if (Build.VERSION.SDK_INT < 24) setOf(OutgoingLinePolicy.LEGACY_SINGLE_LINE)
        else activeSubscriptions(context).map { it.subscriptionId }.filter { it >= 0 && it != Int.MAX_VALUE }.toSet()

    internal fun resolveSubscription(context: Context): Int? {
        if (!hasOutgoingRole(context)) return null
        val legacy = Build.VERSION.SDK_INT < 24
        val configured = if (legacy) OutgoingLinePolicy.LEGACY_SINGLE_LINE else
            SubscriptionManager.getDefaultSmsSubscriptionId()
        return OutgoingLinePolicy.select(configured, activeSubscriptions(context).map { it.subscriptionId }, legacy)
    }

    internal fun canUseSubscription(context: Context, pinned: Int): Boolean =
        hasOutgoingRole(context) && OutgoingLinePolicy.reusable(
            pinned, activeSubscriptions(context).map { it.subscriptionId }, Build.VERSION.SDK_INT < 24
        )

    @Suppress("MissingPermission")
    internal fun hasServiceOnSubscription(context: Context, pinned: Int): Boolean {
        if (!canUseSubscription(context, pinned) || Build.VERSION.SDK_INT < 26) return false
        return runCatching {
            context.getSystemService(android.telephony.TelephonyManager::class.java)
                ?.createForSubscriptionId(pinned)?.serviceState?.state == android.telephony.ServiceState.STATE_IN_SERVICE
        }.getOrDefault(false)
    }

    /** The selected line's actual number, never a learned/global or another SIM's identity. */
    @Suppress("MissingPermission", "DEPRECATION")
    internal fun verifiedOwnNumber(context: Context, pinned: Int): Pair<String, String>? {
        if (pinned < 0) return null
        val subscription = activeSubscriptions(context).singleOrNull { it.subscriptionId == pinned } ?: return null
        val number = runCatching {
            if (Build.VERSION.SDK_INT >= 33) context.getSystemService(SubscriptionManager::class.java)?.getPhoneNumber(pinned)
            else subscription.number
        }.getOrNull().orEmpty()
        if (number.isBlank()) return null
        return number to subscription.countryIso.orEmpty()
    }

    /** Broadcast/single SMS: one provider outbox row + one system send per recipient. */
    fun sendSmsToAll(context: Context, messageId: Long, text: String, addresses: List<String>) {
        val app = context.applicationContext
        Repo.get(app).scope.launch { ordinarySmsSlots.withPermit { sendSmsAwaitHandoff(app, messageId, text, addresses) } }
    }

    /** Await preparation and the actual carrier call, not carrier delivery.
     * The automatic-reply receiver keeps its short wake lease through here. */
    internal suspend fun sendSmsAwaitHandoff(context: Context, messageId: Long, text: String,
                                             addresses: List<String>) {
        val app = context.applicationContext
        val repo = Repo.get(app)
        val targets = addresses.map { PhoneNumberUtils.stripSeparators(it).orEmpty() }
            .distinct()
        val token = repo.beginDispatch(messageId, targets, mms = false) ?: return
        val subscription = repo.db.messages().byId(messageId)?.subId ?: return
        if (!canUseSubscription(app, subscription)) {
            for (target in targets) repo.onDispatchResult(messageId, target, token, 0, false, dispatchFailed = true)
            return
        }
        for (target in targets) {
            try {
                if (!sendSmsSingle(app, repo, messageId, token, text, target, subscription)) {
                    repo.onDispatchResult(messageId, target, token, 0, false, dispatchFailed = true)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                repo.onDispatchResult(messageId, target, token, 0, false, submissionUnknown = true)
            }
        }
    }

    private suspend fun sendSmsSingle(
        context: Context, repo: Repo, messageId: Long, token: String, text: String, dest: String,
        subscription: Int
    ): Boolean {
        if (dest.isBlank() || text.isBlank()) return false
        val smsManager = managerForOutgoing(context, subscription)
        val parts = smsManager.divideMessage(text)?.takeIf { it.isNotEmpty() } ?: return false
        val registered = repo.withOutgoingSmsProviderWrite {
            val rowDate = System.currentTimeMillis()
            val providerId = runCatching {
                val values = ContentValues().apply {
                    put(Telephony.Sms.ADDRESS, dest)
                    put(Telephony.Sms.BODY, text)
                    put(Telephony.Sms.DATE, rowDate)
                    put(Telephony.Sms.READ, 1)
                    put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_OUTBOX)
                    if (subscription >= 0) put("sub_id", subscription)
                }
                context.contentResolver.insert(Telephony.Sms.CONTENT_URI, values)
                    ?.lastPathSegment?.toLongOrNull()
            }.getOrNull()
            val linked = repo.registerDispatch(messageId, dest, token, parts.size, providerId, rowDate)
            if (providerId != null) {
                if (linked) com.shomer.messages.util.BroadcastCopies.recordSms(context, providerId, messageId, rowDate)
                else runCatching {
                    val native = com.shomer.messages.data.ProviderMessageIdentity.read(context, false, providerId)
                        ?.takeIf { it.canDelete && !it.isIncoming && it.cells["date"] == rowDate.toString() &&
                            it.cells["address"] == dest && it.cells["body"] == text &&
                            it.cells["type"] == Telephony.Sms.MESSAGE_TYPE_OUTBOX.toString() }
                        ?: return@runCatching
                    val (guard, args) = native.guard()
                    context.contentResolver.delete(com.shomer.messages.data.ProviderMessageIdentity.uri(false, providerId), guard, args)
                }
            }
            linked
        }
        if (!registered) return false

        val wantDelivery = Prefs.get(context).deliveryReports
        val sentIntents = ArrayList<PendingIntent>(parts.size)
        val deliveredIntents = ArrayList<PendingIntent?>(parts.size)
        for (i in parts.indices) {
            sentIntents += smsCallback(context, messageId, token, dest, i, delivered = false)
            deliveredIntents += if (wantDelivery)
                smsCallback(context, messageId, token, dest, i, delivered = true) else null
        }
        if (!canUseSubscription(context, subscription)) return false
        return repo.dispatchHandoff(messageId, dest, token, listOf(dest), text) {
            smsManager.sendMultipartTextMessage(dest, null, parts, sentIntents, deliveredIntents)
        }
    }

    private fun smsCallback(
        context: Context, messageId: Long, token: String, dest: String, part: Int, delivered: Boolean
    ): PendingIntent {
        val receiver = if (delivered) SmsDeliveredStatusReceiver::class.java else SmsSentStatusReceiver::class.java
        val intent = Intent(context, receiver).apply {
            // PendingIntent extras are not identity. Differentiating by URI
            // avoids hash collisions and stale callbacks being rebound to a retry.
            data = Uri.Builder().scheme("dsms-callback").authority("sms").appendPath(token)
                .appendPath(dest).appendPath(part.toString()).build()
            putExtra(EXTRA_MESSAGE_ID, messageId)
            putExtra(EXTRA_RECIPIENT, dest)
            putExtra(EXTRA_ATTEMPT, token)
            putExtra(EXTRA_PART, part)
        }
        return PendingIntent.getBroadcast(context, 0, intent, piFlags(delivered))
    }

    fun sendMms(
        context: Context, messageId: Long, text: String,
        addresses: List<String>, attachments: List<Triple<String, String, String>>
    ) {
        val app = context.applicationContext
        Repo.get(app).scope.launch { sendMmsAwaitHandoff(app, messageId, text, addresses, attachments) }
    }

    internal suspend fun sendMmsAwaitHandoff(context: Context, messageId: Long, text: String,
                                            addresses: List<String>, attachments: List<Triple<String, String, String>>) {
        val app = context.applicationContext
        val repo = Repo.get(app)
        val m = repo.db.messages().byId(messageId) ?: return
        val convo = repo.db.conversations().byId(m.convoId) ?: return
        val previous = repo.db.dispatches().forMessage(messageId)
        val broadcast = m.address.contains('|') && if (previous.isEmpty())
            (m.dispatchMode.takeIf { it >= 0 } ?: convo.groupMode) == com.shomer.messages.data.GroupMode.BROADCAST
            else previous.all { it.target.isNotEmpty() }
        val targets = if (broadcast) addresses.distinct() else listOf("")
        val token = repo.beginDispatch(messageId, targets, mms = true) ?: return
        val subscription = m.subId
        if (!canUseSubscription(app, subscription)) {
            for (target in targets) repo.onDispatchResult(messageId, target, token, 0, false, dispatchFailed = true)
            return
        }
        OutboundMediaBudget.prepare {
            prepareMms(app, repo, messageId, token, text, addresses, targets, broadcast, attachments, subscription)
        }
    }

    private suspend fun prepareMms(
        context: Context, repo: Repo, messageId: Long, token: String, text: String,
        addresses: List<String>, targets: List<String>, broadcast: Boolean,
        attachments: List<Triple<String, String, String>>, subscription: Int
    ) {
        try {
            // ---- fit the carrier's size budget (engine enforces 800 KB) ----
            // Raw camera photos are megabytes; oversize PDUs fail with the
            // system's IO error (rc=5). Shrink images; refuse what can't shrink.
            // the carrier's own limit for this SIM (the AOSP Messaging approach),
            // minus slop for headers + the SMIL compatibility part
            val limits = com.shomer.messages.util.CarrierMms.limits(context, subscription)
            val cap = limits.maxBytes - 30 * 1024
            com.shomer.messages.util.DiagLog.log(
                context, "mms-send",
                "carrier limits: max=${limits.maxBytes / 1024} KB imgW=${limits.maxImageWidth} imgH=${limits.maxImageHeight}"
            )
            // Memory: the old code read EVERY attachment fully into memory
            // first and kept those copies alive while shrinking (two copies of
            // a multi-MB photo at once). Now sizes come from File.length(), the
            // too-big check runs before anything is read, photos that need
            // shrinking are decoded straight from the file, and each file is
            // read at most once.
            data class Att(val file: File, val size: Long, val mime: String, val name: String)
            // an attachment that can't be read used to be skipped
            // quietly and the MMS went out without it. Now the send stops, the
            // message is marked Failed and a themed message says why.
            suspend fun failUnreadable(name: String, why: String) {
                com.shomer.messages.util.DiagLog.log(
                    context, "mms-send", "REFUSED: attachment $name unreadable ($why) (msg=$messageId)")
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    com.shomer.messages.ui.DsmsToast.makeText(
                        context, context.getString(R.string.attachment_unreadable, name),
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
                for (target in targets) repo.onDispatchResult(messageId, target, token, 0, false, dispatchFailed = true)
            }
            val loaded = ArrayList<Att>()
            for ((path, mime, name) in attachments) {
                val f = try { File(path).takeIf { it.isFile && it.canRead() } } catch (_: Exception) { null }
                if (f == null) { failUnreadable(name, "missing"); return }
                loaded.add(Att(f, f.length(), mime, name))
            }
            val shrinkable = { a: Att ->
                a.mime.startsWith("image/") && !a.mime.equals("image/gif", true)
            }
            // image compression is a user setting, not a baked-in law:
            // Original sends photos untouched (an over-cap message then
            // refuses up front), Large keeps fit-to-carrier behavior,
            // Medium and Small target half / a quarter of the carrier
            // budget with tighter edges — size traded for quality
            val mode = Prefs.get(context).imageCompress
            val fixedBytesL = text.toByteArray().size.toLong() +
                loaded.filter { !shrinkable(it) || mode == "original" }.sumOf { it.size }
            if (fixedBytesL > cap) {
                com.shomer.messages.util.DiagLog.log(
                    context, "mms-send",
                    "REFUSED: non-image attachments total ${fixedBytesL / 1024} KB, over the ~800 KB MMS limit (msg=$messageId)"
                )
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    com.shomer.messages.ui.DsmsToast.makeText(
                        context, R.string.attachment_too_large, android.widget.Toast.LENGTH_LONG
                    ).show()
                }
                for (target in targets) repo.onDispatchResult(messageId, target, token, 0, false, dispatchFailed = true)
                return
            }
            val fixedBytes = fixedBytesL.toInt()
            val imageCount = if (mode == "original") 0 else loaded.count { shrinkable(it) }
            val div = when (mode) { "medium" -> 2; "small" -> 4; else -> 1 }
            val perImageBudget = if (imageCount == 0) 0
                else ((cap - fixedBytes) / imageCount / div).coerceAtLeast(60 * 1024)
            val maxEdge = when (mode) { "medium" -> 1280; "small" -> 1024; else -> 1600 }
            val edge = maxOf(limits.maxImageWidth, limits.maxImageHeight)
                .takeIf { it > 0 }?.coerceAtMost(maxEdge) ?: maxEdge
            val finalAtts = ArrayList<Triple<ByteArray, String, String>>()
            var remaining = cap.toLong() - text.toByteArray().size
            for (a in loaded) {
                if (shrinkable(a) && mode != "original" && a.size > perImageBudget) {
                    val shrunk = com.shomer.messages.util
                        .MediaShrink.shrinkFileToBudget(a.file.absolutePath, perImageBudget, edge)
                    if (shrunk != null) {
                        val jpgName = a.name.substringBeforeLast('.', a.name) + ".jpg"
                        com.shomer.messages.util.DiagLog.log(
                            context, "mms-send",
                            "shrunk ${a.name}: ${a.size / 1024} KB -> ${shrunk.size / 1024} KB"
                        )
                        if (shrunk.size > remaining) { failUnreadable(a.name, "over total carrier limit"); return }
                        remaining -= shrunk.size
                        finalAtts.add(Triple(shrunk, "image/jpeg", jpgName))
                        continue
                    }
                }
                // A failed shrink is not permission to load a huge original.
                if (a.size > remaining || a.size <= 0L) { failUnreadable(a.name, "over carrier limit"); return }
                try {
                    val bytes = ByteArray(a.size.toInt())
                    a.file.inputStream().use { stream ->
                        var offset = 0
                        while (offset < bytes.size) {
                            val read = stream.read(bytes, offset, bytes.size - offset)
                            if (read <= 0) { failUnreadable(a.name, "size changed"); return }
                            offset += read
                        }
                        if (stream.read() != -1) { failUnreadable(a.name, "size changed"); return }
                    }
                    remaining -= bytes.size
                    finalAtts.add(Triple(bytes, a.mime, a.name))
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failUnreadable(a.name, e.javaClass.simpleName); return
                } catch (_: OutOfMemoryError) {
                    failUnreadable(a.name, "out of memory, ${a.size / 1024} KB"); return
                }
            }

            val payloadSize = finalAtts.sumOf { it.first.size.toLong() } + text.toByteArray().size
            if (payloadSize > cap) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    com.shomer.messages.ui.DsmsToast.makeText(
                        context, R.string.attachment_too_large, android.widget.Toast.LENGTH_LONG
                    ).show()
                }
                for (target in targets) repo.onDispatchResult(messageId, target, token, 0, false, dispatchFailed = true)
                return
            }

            val wantReport = Prefs.get(context).deliveryReports
            for (target in targets) {
                val to = if (broadcast) listOf(target) else addresses
                try {
                    repo.withOutgoingMmsProviderWrite {
                        com.klinker.android.send_message.SystemMmsSender.send(
                            context, messageId, text, to, finalAtts,
                            requestDeliveryReport = wantReport,
                            requestReadReport = Prefs.get(context).requestReadReports,
                            groupMms = !broadcast,
                            attemptToken = token,
                            target = target,
                            subscription = subscription,
                            onPrepared = { id, file ->
                                val linked = repo.registerDispatch(messageId, target, token, 1, id, stagedFile = file)
                                if (linked && id != null) com.shomer.messages.util.BroadcastCopies.record(context, id, messageId)
                                linked
                            },
                            handoff = { transmit ->
                                val claimed = canUseSubscription(context, subscription) &&
                                    repo.dispatchHandoff(messageId, target, token, to, text, transmit)
                                if (!claimed) repo.onDispatchResult(messageId, target, token, 0, false, dispatchFailed = true)
                                claimed
                            }
                        )
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Do not fall back to another full send after a partial
                    // broadcast or when handoff to the first route is unclear.
                    com.shomer.messages.util.DiagLog.log(
                        context, "mms-send", "could not submit msg=$messageId: ${e.javaClass.simpleName}")
                    repo.onDispatchResult(messageId, target, token, 0, false, submissionUnknown = true)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            com.shomer.messages.util.DiagLog.log(
                context, "mms-send", "MMS preparation/dispatch failed: msg=$messageId ${e.javaClass.simpleName}")
            for (target in targets) repo.onDispatchResult(messageId, target, token, 0, false, submissionUnknown = true)
        }
    }

    @Suppress("DEPRECATION")
    internal fun managerForOutgoing(context: Context, subscription: Int): android.telephony.SmsManager {
        // Do not use Repo.smsManagerFor's catch-and-default behavior for sends.
        return when {
            subscription < 0 -> android.telephony.SmsManager.getDefault()
            Build.VERSION.SDK_INT >= 31 ->
                checkNotNull(context.getSystemService(android.telephony.SmsManager::class.java))
                    .createForSubscriptionId(subscription)
            else -> android.telephony.SmsManager.getSmsManagerForSubscriptionId(subscription)
        }
    }

    fun statusLabel(context: Context, status: Int): String = when (status) {
        MsgStatus.RETRYING -> context.getString(R.string.auto_retry_waiting)
        MsgStatus.COMPRESSING -> context.getString(R.string.status_compressing)
        MsgStatus.SEND_UNCONFIRMED -> context.getString(R.string.send_unconfirmed)
        MsgStatus.SEND_INTERRUPTED -> context.getString(R.string.send_interrupted)
        MsgStatus.SENDING -> context.getString(com.shomer.messages.R.string.status_sending)
        MsgStatus.SENT -> context.getString(com.shomer.messages.R.string.status_sent)
        MsgStatus.DELIVERED -> context.getString(com.shomer.messages.R.string.status_delivered)
        MsgStatus.FAILED -> context.getString(com.shomer.messages.R.string.status_failed)
        MsgStatus.CANCELED -> context.getString(com.shomer.messages.R.string.status_canceled)
        MsgStatus.SCHEDULED -> context.getString(com.shomer.messages.R.string.status_scheduled)
        MsgStatus.SCHEDULE_ALARM_FAILED -> context.getString(R.string.status_schedule_alarm_failed)
        MsgStatus.SCHEDULE_MISSED -> context.getString(R.string.status_schedule_missed)
        MsgStatus.READ_BY_RECIPIENT -> context.getString(com.shomer.messages.R.string.status_read)
        else -> ""
    }
}
