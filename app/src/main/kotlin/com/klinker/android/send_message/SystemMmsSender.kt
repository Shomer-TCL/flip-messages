package com.klinker.android.send_message

import android.app.PendingIntent
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telephony.SmsManager
import com.android.mms.dom.smil.parser.SmilXmlSerializer
import com.google.android.mms.smil.SmilHelper
import com.google.android.mms.ContentType
import com.google.android.mms.pdu_alt.CharacterSets
import com.google.android.mms.pdu_alt.EncodedStringValue
import com.google.android.mms.pdu_alt.PduBody
import com.google.android.mms.pdu_alt.PduComposer
import com.google.android.mms.pdu_alt.PduHeaders
import com.google.android.mms.pdu_alt.PduPart
import com.google.android.mms.pdu_alt.PduPersister
import com.google.android.mms.pdu_alt.SendReq
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Our own MMS send-request builder over the system pathway.
 *
 * Exists because the engine's builder hardcodes "delivery report: NO" into
 * every outgoing PDU (Transaction.buildPdu), making MMS delivery reports
 * impossible no matter what the settings say. This mirrors that builder
 * faithfully — same SMIL compatibility part, same headers — except the
 * delivery-report flag obeys the app setting, and the persisted store row's
 * id is returned so the caller can link it immediately (which also closes
 * the duplicate-message race at its source).
 *
 * Lives in the engine's package for access to its SMIL helper.
 */
object SystemMmsSender {

    private const val DEFAULT_EXPIRY_TIME = 7L * 24 * 60 * 60 // seconds
    private const val DEFAULT_PRIORITY = PduHeaders.PRIORITY_NORMAL

    /**
     * Builds, persists (outbox) and hands the MMS to the system for sending.
     * Returns the telephony row id of the persisted message.
     * Throws on failure; the caller records the result without silently sending again.
     */
    suspend fun send(
        context: Context,
        appMessageId: Long,
        text: String,
        addresses: List<String>,
        attachments: List<Triple<ByteArray, String, String>>, // bytes, mime, name
        requestDeliveryReport: Boolean,
        requestReadReport: Boolean = false,
        groupMms: Boolean,
        attemptToken: String,
        target: String,
        subscription: Int,
        onPrepared: suspend (Long?, String) -> Boolean,
        handoff: suspend (() -> Unit) -> Boolean
    ): Long? {
        // ---- build the send request (address handling mirrors AOSP Bugle) ----
        val req = SendReq()
        // Only use the authenticated number of the actual selected SIM. An unset From
        // lets the carrier insert its own address. A learned/default-SIM number is not
        // evidence and can send the wrong From on multi-SIM devices.
        val selfNumber = com.shomer.messages.sms.Sender.verifiedOwnNumber(context, subscription)?.first
            ?.let { android.telephony.PhoneNumberUtils.stripSeparators(it) }
            ?.takeIf { n -> n.count { it.isDigit() } in 8..15 }
        val hasEmailRecipient = addresses.any { it.contains("@") }
        if (selfNumber != null) {
            // US email gateways expect the verified subscriber number in national form.
            val fromValue = when {
                hasEmailRecipient && selfNumber.length == 12 && selfNumber.startsWith("+1") -> selfNumber.drop(2)
                hasEmailRecipient && selfNumber.length == 11 && selfNumber.startsWith("1") -> selfNumber.drop(1)
                else -> selfNumber
            }
            req.from = EncodedStringValue(fromValue)
        }

        // TO: emails pass through; phone numbers are stripped of spaces,
        // dashes and parentheses — formatted numbers are another resp=132
        // trigger on strict MMSCs.
        for (r in addresses) {
            val clean = if (r.contains("@")) r
                else android.telephony.PhoneNumberUtils.stripSeparators(r)
            if (!clean.isNullOrBlank()) req.addTo(EncodedStringValue(clean))
        }
        req.date = System.currentTimeMillis() / 1000
        if (hasEmailRecipient && text.isNotBlank()) {
            // EMAIL GATEWAY: the MMS Subject becomes the email's Subject line.
            // We never set one, so gateway mail went out subject-less — a top
            // spam-score trigger (feature phones always sent a subject).
            // First words of the body, ellipsized, like the old phones did.
            val subj = text.take(40).let { if (text.length > 40) it + "\u2026" else it }
            try { req.subject = EncodedStringValue(subj) } catch (_: Exception) {}
        }

        val body = buildBody(text, attachments, hasEmailRecipient)
        val size = attachments.sumOf { it.first.size.toLong() } +
            if (text.isNotBlank()) text.toByteArray(Charsets.UTF_8).size else 0
        if (hasEmailRecipient) {
            val partDesc = (0 until body.partsNum).joinToString(", ") { i ->
                val pp = body.getPart(i)
                String(pp.contentType ?: ByteArray(0)) + ":" +
                    (pp.contentLocation?.let { String(it) } ?: "<no-name>")
            }
            com.shomer.messages.util.DiagLog.log(
                context, "mms-email", "email pdu parts: $partDesc"
            )
        }
        req.body = body
        req.messageSize = size.toLong()
        req.messageClass = PduHeaders.MESSAGE_CLASS_PERSONAL_STR.toByteArray()
        req.expiry = DEFAULT_EXPIRY_TIME
        try {
            req.priority = DEFAULT_PRIORITY
            // THE line the engine got wrong:
            req.deliveryReport =
                if (requestDeliveryReport && !hasEmailRecipient)
                    PduHeaders.VALUE_YES else PduHeaders.VALUE_NO
            // email sends never request a delivery report: stock apps don't,
            // the report is meaningless for a mail hop anyway (the gateway's
            // 129 arrives before the mail is even accepted), and it's one of
            // the few remaining wire differences vs apps that get through
            // Read reports default to VALUE_NO and the default must stay NO.
            // Field evidence: requesting them made recipient phones emit
            // read-rec PDUs that some carriers deliver back as ordinary MMS —
            // phantom duplicate messages. Without the request we still LISTEN,
            // and an unsolicited read-orig-ind (136) marks the message "Read";
            // that already works on some carriers. Users who want read
            // receipts reliably can opt in from Settings, which is the only
            // thing that may set this to YES.
            req.readReport =
                if (requestReadReport) PduHeaders.VALUE_YES else PduHeaders.VALUE_NO
        } catch (_: Exception) {
        }

        // Serialize the bounded PDU before creating a native outbox row.
        // A failed composer/file write cannot leave an unexplained mirror.
        val fileName = "send." + java.util.UUID.randomUUID().toString() + ".dat"
        val sendFile = File(context.cacheDir, fileName)
        val telephonyId: Long?
        try {
            FileOutputStream(sendFile).use { it.write(PduComposer(context, req).make()) }
            val persister = PduPersister.getPduPersister(context)
            val messageUri = persister.persist(
                req, Uri.parse("content://mms/outbox"), true, groupMms, null,
                subscription.takeIf { it >= 0 } ?: Settings.DEFAULT_SUBSCRIPTION_ID
            )
            telephonyId = messageUri?.lastPathSegment?.toLongOrNull()
            // Capture exact identity under the caller's native-copy admission gate.
            if (!onPrepared(telephonyId, fileName)) throw IllegalStateException("MMS send no longer queued")
        } catch (e: Exception) {
            sendFile.delete()
            throw e
        }
        val contentUri = Uri.Builder()
            .authority(context.packageName + ".MmsFileProvider")
            .path(fileName)
            .scheme(ContentResolver.SCHEME_CONTENT)
            .build()

        val overrides = Bundle().apply {
            putBoolean(SmsManager.MMS_CONFIG_GROUP_MMS_ENABLED, groupMms)
            putInt(
                SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE,
                com.shomer.messages.util.CarrierMms.limits(context, subscription).maxBytes
            )
            // Carrier transcoding (Verizon -> QCELP audio, heavy image
            // recompression) is driven by the capabilities we advertise. These
            // are THE keys the platform MmsService injects into the outbound
            // HTTP headers — the same channel Verizon Message+ uses. The
            // library never passes them, which is why setting MmsConfig's
            // static UA had no effect on the wire.
            com.shomer.messages.util.MmsUserAgent
                .applyToOverrides(context, this)
        }

        val sentIntent = Intent(
            context, com.shomer.messages.sms.MmsSentReceiverImpl::class.java
        ).apply {
            putExtra(com.shomer.messages.sms.Sender.EXTRA_MESSAGE_ID, appMessageId)
            putExtra(com.shomer.messages.sms.Sender.EXTRA_ATTEMPT, attemptToken)
            putExtra(com.shomer.messages.sms.Sender.EXTRA_RECIPIENT, target)
            data = Uri.Builder().scheme("dsms-callback").authority("mms")
                .appendPath(attemptToken).appendPath(target.ifEmpty { "group" }).build()
        }
        var flags = PendingIntent.FLAG_ONE_SHOT
        if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
        val pi = PendingIntent.getBroadcast(
            context, appMessageId.toInt(), sentIntent, flags
        )

        // The durable policy/dispatch gate owns the actual framework call.
        // A thrown binder submission may already have taken ownership.
        if (!handoff {
                com.shomer.messages.sms.Sender.managerForOutgoing(context, subscription)
                    .sendMultimediaMessage(context, contentUri, null, overrides, pi)
            }) {
            sendFile.delete()
            throw IllegalStateException("MMS send no longer queued")
        }
        return telephonyId
    }

    /** Actual send-path PDU body, exercised without a carrier in Android QA. */
    internal fun buildBody(text: String, attachments: List<Triple<ByteArray, String, String>>,
                           hasEmailRecipient: Boolean): PduBody {
        val body = PduBody()
        val used = HashSet<String>()
        if (text.isNotBlank()) {
            // EMAIL EXPERIMENT (08-09 log: the one email that got through
            // carried the text as an attached text_0.txt): the gateway names
            // the email attachment after our Content-Location. Sending the
            // text part WITHOUT a filename gives it nothing to attach-as,
            // which is the best available lever for getting it inlined as
            // the email body. Phone-to-phone sends keep the filename —
            // handsets expect it.
            // EMAIL EXPERIMENT round 3 (user's call): national From is the
            // strongest lever found — test it WITH the extensionless part so
            // one clean result answers both delivery AND body inlining. If
            // this bounces, text_N.txt (the once-delivered shape) returns.
            if (hasEmailRecipient) {
                addPart(body, text.toByteArray(Charsets.UTF_8), "text/plain", "text_body")
            } else {
                addPart(body, text.toByteArray(Charsets.UTF_8), "text/plain", "text_0.txt")
            }
        }
        for ((bytes, mime, original) in attachments) {
            // Content-ID is the filename stem; avoid collisions with body, SMIL and
            // other parts. Keep the supplied filename unchanged when it is safe.
            val stem = original.substringBeforeLast('.', original)
            val suffix = original.substringAfterLast('.', "").let { if (it.isNotEmpty() && it != original) ".$it" else "" }
            val reserved = setOf("smil", "text_0", "text_body")
            var name = original
            var n = 2
            while (name.substringBeforeLast('.', name).lowercase(java.util.Locale.ROOT) in reserved ||
                !used.add(name.substringBeforeLast('.', name).lowercase(java.util.Locale.ROOT))) {
                name = "$stem-${n++}$suffix"
            }
            val transported = if (mime.equals("text/plain", true) || mime.equals("text/html", true))
                "application/octet-stream" else mime
            addPart(body, bytes, transported, name)
        }

        // SMIL compatibility part, exactly as the engine does it
        val out = ByteArrayOutputStream()
        SmilXmlSerializer.serialize(SmilHelper.createSmilDocument(body), out)
        val smil = PduPart().apply {
            contentId = "smil".toByteArray()
            contentLocation = "smil.xml".toByteArray()
            contentType = ContentType.APP_SMIL.toByteArray()
            data = out.toByteArray()
        }
        body.addPart(0, smil)

        return body
    }

    private fun addPart(pb: PduBody, bytes: ByteArray, mime: String, name: String): Int {
        val part = PduPart()
        if (mime.startsWith("text")) part.charset = CharacterSets.UTF_8
        part.contentType = mime.toByteArray()
        part.contentLocation = name.toByteArray()
        val dot = name.lastIndexOf('.')
        part.contentId = (if (dot == -1) name else name.substring(0, dot)).toByteArray()
        part.data = bytes
        pb.addPart(part)
        return bytes.size
    }
}
