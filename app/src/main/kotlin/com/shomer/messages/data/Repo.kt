package com.shomer.messages.data

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import androidx.room.withTransaction
import android.telephony.SmsManager
import com.shomer.messages.sms.ScheduledSendReceiver
import com.shomer.messages.sms.Sender
import com.shomer.messages.util.ContactsHelper
import com.shomer.messages.util.ElementExtractor
import com.shomer.messages.util.MessageReactions
import com.shomer.messages.util.PhoneUtils
import com.shomer.messages.util.AutoReply
import com.shomer.messages.util.Prefs
import com.shomer.messages.util.ReactionParser
import com.shomer.messages.util.ReactionSettings
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Simple in-process change bus so open screens refresh after data mutations. */
object ChangeBus {
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    fun register(l: () -> Unit) { listeners.add(l) }
    fun unregister(l: () -> Unit) { listeners.remove(l) }
    fun ping() { main.post { listeners.forEach { it() } } }
}

class Repo private constructor(private val context: Context) {

    val db = AppDb.get(context)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val convoMutex = Mutex()
    // duplicate messages, mostly in groups: every MMS
    // ingest, every SMS insert, and each sync pass now run one at a time.
    // Before, the MMS receiver and the observer-driven sync (and two
    // overlapping sync passes) could ingest the SAME telephony row at once:
    // both passed the "already linked?" check at the top of ingestMms and
    // both inserted — the window is the whole ingest (address + part reads,
    // part copies), so it was widest for group MMS with many recipients
    // and pictures.
    private val mmsIngestMutex = Mutex()
    private val smsInsertMutex = Mutex()
    private val syncMutex = Mutex()

    // transaction ids we've already fired a sync-path fallback download for, so
    // repeated observer passes don't kick off the same download over and over
    // m_ids whose "no SENT row" miss has been logged once already
    private val unmatchedIndicationLogged =
        java.util.Collections.synchronizedSet(HashSet<String>())

    private val downloadFallbackAttempts =
        java.util.Collections.synchronizedSet(HashSet<String>())

    // telephony rows whose email-address diagnostic already printed this run —
    // the per-sync repetition of that line flooded the DiagLog ring buffer and
    // rotated real history out of field logs
    private val emailDiagLogged =
        java.util.Collections.synchronizedSet(HashSet<Long>())

    // inbox MMS rows whose ingest DROP reason already printed this run (the
    // sync loop revisits rows every few seconds; one line per row is enough)
    private val ingestDropLogged =
        java.util.Collections.synchronizedSet(HashSet<String>())

    // one-shot snapshot: if the field ever shows legit senders detected as
    // "own", this line tells us whether ownNumbers is polluted and from where
    @Volatile private var ownNumbersSnapshotLogged = false
    private fun logOwnNumbersSnapshotOnce() {
        if (ownNumbersSnapshotLogged) return
        ownNumbersSnapshotLogged = true
        try {
            val prefs = Prefs.get(context)
            com.shomer.messages.util.DiagLog.log(
                context, "mms-ingest",
                "own-numbers snapshot: sim=${simOwnNumbers.joinToString()} " +
                    "learned=${prefs.learnedOwnNumbers.joinToString()} " +
                    "blockedList=${prefs.blockedNumbers.size}"
            )
        } catch (_: Exception) {}
    }

    // bounce rows whose side effects (FAIL the original + system line)
    // already ran. The 08-09 field log shows one bounce row re-running FIVE
    // times across sync passes — spamming rejection notes and failing the
    // NEXT email message. Memory set for this run; the provider row's read
    // flag makes it restart-proof.
    private val readRecScanLogged =
        java.util.Collections.synchronizedSet(HashSet<Long>())

    private val bounceProcessed =
        java.util.Collections.synchronizedSet(HashSet<Long>())

    private fun bounceRowDone(mmsId: Long): Boolean = try {
        var done = false
        context.contentResolver.query(
            Uri.parse("content://mms/$mmsId"), arrayOf("read"), null, null, null
        )?.use { c -> if (c.moveToFirst()) done = c.getInt(0) == 1 }
        done
    } catch (_: Exception) { false }

    private fun markBounceRowDone(mmsId: Long) {
        try {
            val cv = android.content.ContentValues(1).apply { put("read", 1) }
            context.contentResolver.update(Uri.parse("content://mms/$mmsId"), cv, null, null)
        } catch (_: Exception) {}
    }

    private fun logIngestDrop(mmsId: Long, reason: String) {
        if (ingestDropLogged.add("$mmsId:$reason")) {
            com.shomer.messages.util.DiagLog.log(
                context, "mms-ingest", "drop tid=$mmsId reason=$reason"
            )
        }
    }

    // ============================== Conversations ==============================

    // Existing keys used only a phone-number suffix. Preserve those threads
    // without routing a different country/number into their message history.
    suspend fun findConversationForAddresses(addresses: Collection<String>): ConversationEntity? {
        val key = PhoneUtils.convoKey(addresses)
        db.conversations().byKey(key)?.let { return it }
        val legacy = db.conversations().byKey(PhoneUtils.legacyConvoKey(addresses)) ?: return null
        return legacy.takeIf { PhoneUtils.convoKey(it.addressList()) == key }
    }

    suspend fun getOrCreateConversation(addresses: List<String>): ConversationEntity = convoMutex.withLock {
        val clean = addresses.map { it.trim() }.filter { it.isNotBlank() }.distinctBy { PhoneUtils.normalize(it) }
        val key = PhoneUtils.convoKey(clean)
        findConversationForAddresses(clean)?.let { return it }
        if (clean.size > 1) {
            // MULTIPLE group chats with the same members are allowed — never
            // merge them. But the transport can only hand us the member set,
            // so when the exact key misses, an incoming group message must
            // still land in the RIGHT one of them: route it to the
            // most-recently-active conversation with exactly these members
            // (snippetDate = last message activity), leaving every
            // conversation and its key untouched.
            val want = clean.map { PhoneUtils.normalize(it) }.toSet()
            val match = db.conversations().allGroups()
                .filter { g ->
                    g.addressList().map { PhoneUtils.normalize(it) }.toSet() == want
                }
                .maxByOrNull { it.snippetDate }
            if (match != null) {
                com.shomer.messages.util.DiagLog.log(
                    context, "convo",
                    "same-member group routed to most recent convo=${match.id} " +
                        "(of key '$key' miss)"
                )
                return match
            }
        }
        val isGroup = clean.size > 1
        val defaultMode =
            if (Prefs.get(context).defaultGroupMode == "group_mms") GroupMode.GROUP_MMS else GroupMode.BROADCAST
        // restore speed: during a full import the names/photos are filled in
        // ONE pass at the end (refreshContactNames), not 2 contact lookups
        // per new chat here
        val names = if (bulkImporting) clean.map { "" }
            else clean.map { ContactsHelper.lookupName(context, it) ?: "" }
        val photo = if (bulkImporting || isGroup) "" else ContactsHelper.lookupPhoto(context, clean.first()) ?: ""
        val c = ConversationEntity(
            convoKey = key,
            addresses = clean.joinToString("|"),
            cachedNames = names.joinToString("|"),
            cachedPhotoUri = photo,
            isGroup = isGroup,
            groupMode = defaultMode
        )
        val id = db.conversations().insert(c)
        return if (id > 0) c.copy(id = id) else db.conversations().byKey(key)!!
    }

    suspend fun refreshAllConversationSummaries() {
        db.conversations().all().forEach { refreshConversation(it.id) }
    }

    suspend fun refreshConversation(convoId: Long, allowTrim: Boolean = true) {
        val convo = db.conversations().byId(convoId) ?: return
        val newest = db.messages().newest(convoId)
        val unread = db.messages().unreadCount(convoId)
        val snippet = newest?.let { snippetFor(it) } ?: ""
        db.conversations().updateSummary(
            convoId, snippet, newest?.date ?: convo.snippetDate, newest?.isMine ?: false, unread
        )
        if (allowTrim) maybeTrimConversation(convoId)
    }

    private suspend fun maybeTrimConversation(convoId: Long) {
        val prefs = Prefs.get(context)
        if (!prefs.autoDeleteOld || NotesChat.isNotes(db.conversations().byId(convoId))) return
        if (trimCompletedHistory(convoId, prefs.autoDeleteKeep)) {
            refreshConversation(convoId, allowTrim = false)
        }
    }

    private suspend fun trimCompletedHistory(convoId: Long, keep: Int): Boolean {
        if (keep < 1) return false
        var changed = false
        for (m in db.messages().messagesBeyondKeep(convoId, keep)) {
            val parts = db.withTransaction {
                // A user can lock a row while an older victim snapshot is in
                // flight. Recheck before touching its files or provider copy.
                val current = db.messages().retentionVictim(m.id) ?: return@withTransaction null
                if (current.convoId != convoId) return@withTransaction null
                val owned = db.parts().byMessage(current.id)
                deleteFromTelephony(current)
                db.parts().deleteByMessage(current.id)
                db.elements().deleteByMessage(current.id)
                db.messages().hardDelete(current.id)
                owned
            } ?: continue
            changed = true
            for (part in parts) {
                if (db.parts().countByPath(part.filePath) == 0) runCatching { File(part.filePath).delete() }
            }
        }
        return changed
    }

    private fun senderNameOf(m: MessageEntity, convo: ConversationEntity?): String {
        if (m.isMine) return ""
        val addrs = convo?.addressList().orEmpty()
        val names = convo?.nameList().orEmpty()
        val want = PhoneUtils.normalize(m.address)
        val i = addrs.indexOfFirst { PhoneUtils.normalize(it) == want }
        return names.getOrNull(i)?.takeIf { it.isNotBlank() } ?: m.address
    }

    private fun toReactionItem(
        m: MessageEntity,
        parts: List<PartEntity>,
        convo: ConversationEntity?
    ): MessageReactions.Item {
        val skip = m.status == MsgStatus.SCHEDULED || m.status == MsgStatus.NOTE ||
            MmsStub.isStub(m.body)
        return MessageReactions.Item(
            id = m.id,
            body = m.body,
            date = m.date,
            isMine = m.isMine,
            address = m.address,
            senderName = senderNameOf(m, convo),
            eligible = !skip,
            mimeTypes = parts.map { it.mimeType }
        )
    }

    /**
     * Short chat-list / notification text when [m] is a matched incoming
     * reaction. Null if it should stay a normal snippet. Looks at a small
     * recent window only — not a per-row scan of the whole thread.
     */
    suspend fun reactionPreviewText(m: MessageEntity): String? {
        if (!ReactionSettings.enabled(context) || m.body.isBlank()) return null
        val parsed = ReactionParser.parse(m.body) ?: return null
        if (parsed.kind == ReactionParser.Kind.EDIT) return null
        val recent = db.messages().latest(m.convoId, 80).reversed()
        if (recent.isEmpty()) return null
        val parts = db.parts().byMessages(recent.map { it.id }).groupBy { it.messageId }
        val convo = db.conversations().byId(m.convoId)
        val items = recent.map { toReactionItem(it, parts[it.id].orEmpty(), convo) }
        val preview = MessageReactions.preview(m.id, items) ?: return null
        return MessageReactions.formatPreview(
            preview,
            context.getString(com.shomer.messages.R.string.reaction_you),
            context.getString(com.shomer.messages.R.string.reaction_your_message)
        )
    }

    private suspend fun snippetFor(m: MessageEntity): String {
        if (MmsStub.isStub(m.body)) return context.getString(
            com.shomer.messages.R.string.snippet_mms_pending)
        if (m.body.isNotBlank()) {
            reactionPreviewText(m)?.let { return it.take(120) }
            return m.body.take(120)
        }
        if (m.isMms) {
            val parts = db.parts().byMessage(m.id)
            val p = parts.firstOrNull()
            return when {
                p == null -> context.getString(com.shomer.messages.R.string.mms_content_unavailable_short)
                p.isImage() -> "Picture"
                p.isVideo() -> "Video"
                p.isAudio() -> "Audio"
                p.isVCard() -> "Contact"
                else -> "Attachment"
            }
        }
        return ""
    }

    // ============================== Incoming ==============================

    /** Store an incoming SMS. Also writes it to the system provider (default-app duty).
     *  Returns the stored message + its conversation, or null when the sender is number-blocked. */
    suspend fun receiveSms(
        address: String, body: String, date: Long, subId: Int, sentAt: Long = 0L
    ): Pair<MessageEntity, ConversationEntity>? = withContext(Dispatchers.IO) {
        if (isNumberBlocked(address)) return@withContext null
        // provider row + our row as one step: the sync pass can no longer see
        // the provider row before our row exists and add a second copy
        smsInsertMutex.withLock { receiveSmsLocked(address, body, date, subId, sentAt) }
    }

    /** a TRUE re-delivery is the same SMS again: same sender,
     *  same text AND the same network time stamp (the service centre's
     *  stamp inside the SMS, [sentAt]). It is kept in the system store's
     *  date_sent column, so look there. */
    private fun isRedelivery(address: String, body: String, sentAt: Long): Boolean {
        if (sentAt <= 0L || body.isBlank()) return false
        return try {
            context.contentResolver.query(Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms._ID),
                "${Telephony.Sms.TYPE} = ? AND ${Telephony.Sms.ADDRESS} = ? AND " +
                    "${Telephony.Sms.BODY} = ? AND ${Telephony.Sms.DATE_SENT} = ?",
                arrayOf(Telephony.Sms.MESSAGE_TYPE_INBOX.toString(), address, body, sentAt.toString()),
                null)?.use { it.moveToFirst() } ?: false
        } catch (_: Exception) { false }
    }

    private suspend fun receiveSmsLocked(
        address: String, body: String, date: Long, subId: Int, sentAt: Long
    ): Pair<MessageEntity, ConversationEntity>? {
        // only a true re-delivery (same sender, text AND network
        // time stamp) is dropped. Before, ANY same text from the same person
        // within 10 s was dropped ("ok" then "ok" lost the second one).
        if (isRedelivery(address, body, sentAt)) {
            com.shomer.messages.util.DiagLog.log(
                context, "sms-ingest", "duplicate SMS re-delivery from $address skipped (same network stamp)")
            return null
        }
        // a text the user sent to their OWN number comes back as an
        // incoming copy. Pair it with the sent one (oldest unpaired sent text
        // with the same words in the last 15 min) and show it once: the sent
        // bubble gets "Delivered". Each echo pairs with one sent copy, so
        // sending "ok" twice still shows two. Only when the sender is known
        // to be this phone's own number (SIM or learned), never for others.
        if (body.isNotBlank() && PhoneUtils.normalize(address).let { n ->
                n.isNotEmpty() && n in ownNumbers }) {
            val c0 = getOrCreateConversation(listOf(address))
            val sent = db.messages().unpairedSelfSent(c0.id, body, date - 15 * 60_000L, date + 60_000L)
            if (sent != null) {
                db.messages().appendDeliveryDebug(sent.id, "[self-echo]")
                if (sent.status == MsgStatus.SENT || sent.status == MsgStatus.SENDING) {
                    db.messages().setStatus(sent.id, MsgStatus.DELIVERED)
                }
                refreshConversation(c0.id)
                ChangeBus.ping()
                com.shomer.messages.util.DiagLog.log(
                    context, "sms-ingest", "text to own number: incoming copy paired with sent #${sent.id}")
                return null
            }
        }

        // 1) system provider (OS compatibility)
        val telephonyId = try {
            val values = ContentValues().apply {
                put(Telephony.Sms.ADDRESS, address)
                put(Telephony.Sms.BODY, body)
                put(Telephony.Sms.DATE, date)
                // the network stamp: how a true re-delivery is recognised
                if (sentAt > 0L) put(Telephony.Sms.DATE_SENT, sentAt)
                put(Telephony.Sms.READ, 0)
                put(Telephony.Sms.SEEN, 0)
                put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
            }
            context.contentResolver.insert(Telephony.Sms.CONTENT_URI, values)?.lastPathSegment?.toLongOrNull()
        } catch (_: Exception) { null }

        // 2) our DB
        val convo = getOrCreateConversation(listOf(address))
        val blocked = matchesKeyword(body, address)
        val msg = MessageEntity(
            convoId = convo.id, address = address, body = body, date = date,
            isMine = false, status = MsgStatus.RECEIVED, read = false,
            subId = subId, blockedByKeyword = blocked,
            telephonyId = telephonyId, telephonyIsMms = false
        )
        val id = db.messages().insert(msg)
        com.shomer.messages.ui.IncomingArrivals.record(context)
        extractElements(id, body)
        refreshConversation(convo.id)
        ChangeBus.ping()
        return Pair(msg.copy(id = id), convo)
    }

    // ============================== Auto-reply ==============================

    /** Fire-and-forget auto-reply for a freshly stored incoming message.
     *  The decision (AutoReply.decide) writes its bookkeeping synchronously so
     *  two arrivals a second apart can't both pass the frequency window; the
     *  reply itself waits out the configured delay and is cancelled when a
     *  newer message lands in the conversation first (the user answered it
     *  themselves). */
    fun maybeAutoReply(convo: ConversationEntity, msg: MessageEntity) {
        scope.launch {
            try {
                if (msg.blockedByKeyword) return@launch
                val p = Prefs.get(context)
                val text = AutoReply.decide(p, convo, msg) ?: return@launch
                val delayMs = p.arDelaySeconds.coerceIn(0, 120) * 1000L
                if (delayMs > 0) kotlinx.coroutines.delay(delayMs)
                val newest = db.messages().newest(convo.id)
                if (newest != null && newest.id != msg.id && newest.date >= msg.date) {
                    return@launch
                }
                val addr = convo.addressList().firstOrNull().orEmpty()
                sendText(convo.id, text)
            } catch (e: Exception) {
                com.shomer.messages.util.DiagLog.log(
                    context, "auto-reply", "send failed: ${e.message}")
            }
        }
    }

    /** Follow the exact provider result. An observer may already have imported
     * the row, but only one live callback can claim its notification. */
    suspend fun notePersistedIncomingMms(messageUri: Uri) = withContext(Dispatchers.IO) {
        if (messageUri.scheme != "content" || messageUri.authority != "mms") return@withContext
        val mmsId = messageUri.lastPathSegment?.toLongOrNull()?.takeIf { it > 0 } ?: return@withContext
        val exact = android.content.ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, mmsId)
        val date = context.contentResolver.query(
            exact, arrayOf(Telephony.Mms.DATE, Telephony.Mms.MESSAGE_BOX, Telephony.Mms.MESSAGE_TYPE),
            null, null, null
        )?.use { c ->
            if (c.moveToFirst() && c.getInt(1) == Telephony.Mms.MESSAGE_BOX_INBOX &&
                c.getInt(2) == com.google.android.mms.pdu_alt.PduHeaders.MESSAGE_TYPE_RETRIEVE_CONF
            ) c.getLong(0) * 1000L else null
        } ?: return@withContext
        val result = mmsIngestMutex.withLock {
            val inbox = Telephony.Mms.MESSAGE_BOX_INBOX
            val ingested = ingestMmsLocked(mmsId, date, inbox, bulk = false)
            val msg = (ingested?.first ?: db.messages().byTelephonyMms(mmsId))
                ?.takeUnless { it.isMine || MmsStub.isStub(it.body) } ?: return@withLock null
            val convo = ingested?.second ?: db.conversations().byId(msg.convoId) ?: return@withLock null
            if (db.messages().claimIncomingNotice(msg.id) != 1) null else msg to convo
        } ?: return@withContext
        val (msg, convo) = result
        if (!msg.blockedByKeyword && !com.shomer.messages.util.ManualDownloads.shouldSilence(convo.id)) {
            com.shomer.messages.notify.NotificationHelper.notifyMessage(context, convo, msg)
        }
        maybeAutoReply(convo, msg)
    }

    /** Record a number as belonging to THIS phone (learned from sent messages). */
    init {
        // one-time repair for devices polluted by the old per-row learning:
        // wipe the learned set and let the trustworthy sources (send path,
        // import majority vote) rebuild it. SIM-reported numbers are separate
        // and unaffected.
        try {
            val prefs = Prefs.get(context)
            if (!prefs.learnedNumbersReset) {
                val old = prefs.learnedOwnNumbers
                prefs.learnedOwnNumbers = emptySet()
                prefs.learnedNumbersReset = true
                if (old.isNotEmpty()) {
                    com.shomer.messages.util.DiagLog.log(
                        context, "mms-ingest",
                        "learned own-numbers reset (were: ${old.joinToString()}) — " +
                            "will re-learn from send path / import vote"
                    )
                }
            }
        } catch (_: Exception) {}
    }

    private fun learnOwnNumbers(addresses: Collection<String>) {
        if (addresses.isEmpty()) return
        val prefs = Prefs.get(context)
        val current = prefs.learnedOwnNumbers
        val add = addresses.map { PhoneUtils.normalize(it) }
            .filter { it.isNotBlank() && it !in current }
        if (add.isNotEmpty()) prefs.learnedOwnNumbers = current + add
    }

    private val ownNumbers: Set<String>
        get() = simOwnNumbers + Prefs.get(context).learnedOwnNumbers

    /** Restore needs the combined own-number set to write correct system rows. */
    suspend fun ownNumbersForRestore(): Set<String> =
        withContext(Dispatchers.IO) { ownNumbers }

    /** Cheap synchronous copy for display filtering (prefs + cached SIM set). */
    fun ownNumbersForDisplay(): Set<String> = ownNumbers

    /** This phone's own numbers per the SIM — best effort, empty on many SIMs. */
    private val simOwnNumbers: Set<String> by lazy {
        val out = HashSet<String>()
        try {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as android.telephony.TelephonyManager
            @Suppress("DEPRECATION")
            tm.line1Number?.takeIf { it.isNotBlank() }?.let { out.add(PhoneUtils.normalize(it)) }
        } catch (_: Exception) {}
        try {
            val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE)
                as android.telephony.SubscriptionManager
            @Suppress("DEPRECATION")
            sm.activeSubscriptionInfoList?.forEach { info ->
                @Suppress("DEPRECATION")
                info.number?.takeIf { it.isNotBlank() }?.let { out.add(PhoneUtils.normalize(it)) }
            }
        } catch (_: Exception) {}
        out
    }

    /** Re-read an MMS's text content (parts + subject) — used to heal blank rows. */
    private fun mmsBodyFor(mmsId: Long): String {
        var body = ""
        try {
            context.contentResolver.query(
                Uri.parse("content://mms/part"), arrayOf("_id", "ct", "text"),
                "mid = ?", arrayOf(mmsId.toString()), null
            )?.use { c ->
                while (c.moveToNext()) {
                    if (MmsContentPolicy.partKind(c.getString(1).orEmpty()) != "text/plain") continue
                    val pid = c.getLong(0)
                    val t = c.getString(2)?.takeIf { it.isNotEmpty() } ?: try {
                        context.contentResolver.openInputStream(Uri.parse("content://mms/part/$pid"))
                            ?.use { it.readBytes().toString(Charsets.UTF_8) }
                    } catch (_: Exception) { null }
                    if (!t.isNullOrBlank()) body = if (body.isBlank()) t else body + "\n" + t
                }
            }
        } catch (_: Exception) {}
        val subject = mmsSubject(mmsId)
        if (subject.isNotBlank() && !body.contains(subject)) {
            body = if (body.isBlank()) subject else subject + "\n" + body
        }
        return body
    }

    /** MMS subject, charset-decoded. Many senders put the actual message text here. */
    private fun mmsSubject(mmsId: Long): String {
        return try {
            context.contentResolver.query(
                Uri.parse("content://mms"), arrayOf("sub", "sub_cs"),
                "_id = ?", arrayOf(mmsId.toString()), null
            )?.use { c ->
                if (!c.moveToFirst()) return ""
                val raw = c.getString(0) ?: return ""
                if (raw.isBlank()) return ""
                val cs = c.getInt(1)
                var decoded = try {
                    com.google.android.mms.pdu_alt.EncodedStringValue(
                        cs, raw.toByteArray(Charsets.ISO_8859_1)
                    ).string
                } catch (_: Throwable) {
                    raw
                }
                // some phones store the subject as plain readable text: if decoding
                // produced replacement garbage, the raw value was already correct
                if (decoded.contains('\uFFFD')) decoded = raw
                val cleaned = decoded.trim()
                if (cleaned.lowercase() in setOf("no subject", "(no subject)", "nosubject")) ""
                else cleaned
            } ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    @SuppressLint("Range")
    suspend fun ingestMms(mmsId: Long, dateMs: Long, msgBox: Int, bulk: Boolean = false): Pair<MessageEntity, ConversationEntity>? =
        withContext(Dispatchers.IO) { mmsIngestMutex.withLock { ingestMmsLocked(mmsId, dateMs, msgBox, bulk) } }

    private suspend fun ingestMmsLocked(mmsId: Long, dateMs: Long, msgBox: Int, bulk: Boolean): Pair<MessageEntity, ConversationEntity>? = withContext(Dispatchers.IO) {
        // broadcast copies are machinery of the broadcast illusion — the one
        // real message already lives in the broadcast conversation. EVERY
        // ingest route (sync loops, sent-confirmation, push) funnels through
        // here, so this is the single authoritative guard against the copy
        // reappearing as a "new" message in the one-to-one thread.
        if (com.shomer.messages.util.BroadcastCopies.isCopy(context, mmsId)) {
            if (msgBox == Telephony.Mms.MESSAGE_BOX_INBOX) logIngestDrop(mmsId, "broadcast-copy")
            return@withContext null
        }
        val resolver = context.contentResolver
        val isMine = msgBox != Telephony.Mms.MESSAGE_BOX_INBOX

        // phantom-MMS-via-email diagnostics: every ingest of a row involving
        // an email address gets a line, so a ghost message can be traced to
        // the exact telephony row and box that produced it
        run {
            try {
                context.contentResolver.query(
                    android.net.Uri.parse("content://mms/$mmsId/addr"),
                    arrayOf("address", "type"), null, null, null
                )?.use { c ->
                    val sb = StringBuilder()
                    while (c.moveToNext()) {
                        val a = c.getString(0) ?: continue
                        if (a.contains("@")) sb.append("[t=${c.getInt(1)}]$a ")
                    }
                    if (sb.isNotEmpty() && emailDiagLogged.add(mmsId)) {
                        com.shomer.messages.util.DiagLog.log(
                            context, "mms-email",
                            "ingest tid=$mmsId box=$msgBox addrs: $sb"
                        )
                    }
                    if (msgBox == Telephony.Mms.MESSAGE_BOX_INBOX &&
                        sb.contains("MAILER-DAEMON", ignoreCase = true)
                    ) {
                        // SUPPRESSION is unconditional — the 0.9.106 gate
                        // wrapped it together with the side effects, so an
                        // already-processed bounce row fell through to normal
                        // ingest and appeared as a blank MAILER-DAEMON message
                        // (08-09 21:51 log, msg=1065). Side effects run once.
                        if (bounceProcessed.add(mmsId) && !bounceRowDone(mmsId)) {
                        markBounceRowDone(mmsId)
                        // the carrier bounced an email-MMS (spam rejection).
                        // The bounce PDU has no displayable text — ingesting it
                        // produced a BLANK message "from unknown". Instead:
                        // mark the pending original FAILED, drop a system line
                        // into ITS conversation saying why, and suppress the
                        // bounce entirely.
                        val cutoff = System.currentTimeMillis() - 2L * 3600 * 1000
                        // only messages the carrier CONFIRMED (post send-conf)
                        // can be failed by a bounce — the 08-09 log shows a
                        // stale bounce re-run marking a message FAILED while
                        // it was still SENDING, before its own conf arrived
                        db.messages().ownEmailSince(cutoff)
                            .firstOrNull {
                                it.status == MsgStatus.SENT ||
                                    it.status == MsgStatus.DELIVERED ||
                                    // a send whose conf never came (builder
                                    // fallback limbo) may only exist as a
                                    // long-stuck SENDING — a bounce is
                                    // allowed to fail it after a minute
                                    (it.status == MsgStatus.SENDING &&
                                        System.currentTimeMillis() - it.date > 60_000L)
                            }?.let { orig ->
                                db.messages().setStatus(orig.id, MsgStatus.FAILED)
                                db.messages().insert(
                                    MessageEntity(
                                        convoId = orig.convoId,
                                        address = com.shomer.messages
                                            .ui.MessageRow.SYSTEM_ADDRESS,
                                        body = context.getString(
                                            com.shomer.messages
                                                .R.string.carrier_rejected_note
                                        ),
                                        date = System.currentTimeMillis(),
                                        isMine = false,
                                        status = MsgStatus.RECEIVED,
                                        read = true, elementsExtracted = true
                                    )
                                )
                                refreshConversation(orig.convoId)
                                com.shomer.messages.util.DiagLog.log(
                                    context, "mms-email",
                                    "carrier bounce: marked msg=${orig.id} " +
                                        "(${orig.address}) FAILED + note added"
                                )
                            }
                        }
                        com.shomer.messages.util.DiagLog.log(
                            context, "mms-email",
                            "carrier bounce tid=$mmsId suppressed (blank phantom)"
                        )
                        return@withContext null
                    }
                }
            } catch (_: Exception) {}
        }

        // the content observer and the MMS receiver can both try to ingest the same
        // message; the loser of that race used to create a blank duplicate. Ingest
        // each telephony row exactly once — and if the first pass caught it before
        // its text parts were written (blank body), heal it now instead.
        db.messages().byTelephonyMms(mmsId)?.let { existing ->
            if (existing.isMine) {
                // the engine moves the box (outbox -> sent/failed) after we linked:
                // reflect reality on our row
                val boxNow = try {
                    resolver.query(Uri.parse("content://mms"), arrayOf("msg_box"),
                        "_id = ?", arrayOf(mmsId.toString()), null)?.use { c ->
                        if (c.moveToFirst()) c.getInt(0) else 0
                    } ?: 0
                } catch (_: Exception) { 0 }
                applyBoxHeal(existing, boxNow)
            }
            healExistingMms(existing, mmsId)
            return@withContext null
        }

        // not downloaded yet (notification-ind): show a placeholder, not a blank row
        var mType = 0
        var trId: String? = null
        try {
            resolver.query(Uri.parse("content://mms"), arrayOf("m_type", "tr_id"),
                "_id = ?", arrayOf(mmsId.toString()), null)?.use { c ->
                if (c.moveToFirst()) { mType = c.getInt(0); trId = c.getString(1) }
            }
        } catch (_: Exception) {}
        // when auto-download is ON, the notification-ind is transient bookkeeping —
        // the downloaded copy (132) arrives moments later. Ingesting it created a
        // phantom "not downloaded" message next to every MMS.
        if (mType == 130) {
            val auto = Prefs.get(context).autoDownloadMms
            com.shomer.messages.util.DiagLog.log(
                context, "mms-ingest",
                "notification-ind (m_type=130) mmsId=$mmsId tr_id=$trId autoDownload=$auto"
            )
            if (auto) {
                // Auto-download on: normally MmsPushReceiver downloads this and
                // we never see the bare 130 here. But on some carriers/ROMs
                // (Visible and other Verizon MVNOs seen in the field) our WAP
                // push receiver doesn't win the broadcast, so the only thing
                // that noticed this message is the content-observer sync — and
                // if we just drop it, the MMS is lost forever. Safety net:
                // kick off the download ourselves for any 130 that has a
                // content location and no downloaded (132) twin yet.
                var already132 = false
                var ctLoc: String? = null
                var subId130 = -1
                try {
                    if (!trId.isNullOrBlank()) {
                        resolver.query(Uri.parse("content://mms"), arrayOf("_id"),
                            "m_type = 132 AND tr_id = ?", arrayOf(trId), null)
                            ?.use { c -> already132 = c.count > 0 }
                    }
                    resolver.query(Uri.parse("content://mms"),
                        arrayOf("ct_l", "sub_id"), "_id = ?",
                        arrayOf(mmsId.toString()), null)?.use { c ->
                        if (c.moveToFirst()) {
                            ctLoc = c.getString(0)
                            subId130 = try { c.getInt(1) } catch (_: Exception) { -1 }
                        }
                    }
                } catch (_: Exception) {}
                if (!already132 && !ctLoc.isNullOrBlank() &&
                    !com.shomer.messages.sms.MmsPushReceiver
                        .isDownloadInFlight(trId) &&
                    downloadFallbackAttempts.add(trId ?: mmsId.toString())
                ) {
                    com.shomer.messages.util.DiagLog.log(
                        context, "mms-ingest",
                        "push receiver missed it — downloading from sync (mmsId=$mmsId)"
                    )
                    try {
                        com.shomer.messages.sms.MmsPushReceiver.fetch(
                            context, ctLoc!!, trId ?: "", null, subId130
                        )
                    } catch (e: Exception) {
                        com.shomer.messages.util.DiagLog.log(
                            context, "mms-ingest", "sync download kickoff failed: $e"
                        )
                    }
                }
                return@withContext null
            }
        }
        val notDownloaded = mType == 130
        // the mms table also holds protocol rows with no content — delivery reports,
        // delivery-ind (134): the carrier's "your picture message was delivered"
        // notice. Match it to the sent message via the MMS Message-ID and mark
        // that message delivered, then skip ingesting the notice itself.
        if (mType == 134 || mType == 136) {
            handleMmsIndication(mmsId, mType)
            return@withContext null
        }

        // read reports, acknowledgements (m_type 129/131/133/135/136...). These
        // imported as BLANK messages next to the real MMS. Only actual messages pass:
        // 128 = outgoing send-request, 132 = downloaded incoming, 130 = placeholder.
        if (mType != 0 && mType != 128 && mType != 130 && mType != 132) {
            if (msgBox == Telephony.Mms.MESSAGE_BOX_INBOX) logIngestDrop(mmsId, "mtype=$mType")
            return@withContext null
        }

        // a downloaded copy replaces its own notification placeholder (matched by
        // transaction id) — covers users who toggled auto-download mid-stream
        if (mType == 132 && !trId.isNullOrBlank()) {
            try {
                var alreadyHave = false
                var existingMsgId = 0L
                resolver.query(Uri.parse("content://mms"), arrayOf("_id"),
                    "m_type = 132 AND tr_id = ? AND _id != ?",
                    arrayOf(trId, mmsId.toString()), null)?.use { c ->
                    while (c.moveToNext()) {
                        db.messages().byTelephonyMms(c.getLong(0))?.let { existing ->
                            alreadyHave = true
                            existingMsgId = existing.id
                        }
                    }
                }
                if (alreadyHave) {
                    // The carrier's push retry can deliver the SAME message a
                    // second time TRANSCODED DIFFERENTLY — field logs showed one
                    // copy as audio/vnd.qcelp (undecodable on most phones) and
                    // the retry as audio/amr seconds later. Blindly keeping the
                    // first copy threw the playable one away. Keep whichever
                    // copy has usable audio.
                    val newIsBetter = copyHasPlayableAudio(mmsId) &&
                        !messageHasPlayableAudio(existingMsgId)
                    if (newIsBetter) {
                        com.shomer.messages.util.DiagLog.log(
                            context, "mms-ingest",
                            "duplicate tr_id=$trId tid=$mmsId has PLAYABLE audio while the " +
                                "stored copy is undecodable — replacing the stored copy"
                        )
                        try { deleteMessage(existingMsgId) } catch (_: Exception) {}
                        // fall through and ingest this better copy
                    } else {
                        com.shomer.messages.util.DiagLog.log(
                            context, "mms-ingest",
                            "duplicate incoming copy tr_id=$trId tid=$mmsId — deleted (carrier push retry)"
                        )
                        try { resolver.delete(Uri.parse("content://mms/$mmsId"), null, null) } catch (_: Exception) {}
                        return@withContext null
                    }
                }
            } catch (_: Exception) {}
            try {
                resolver.query(Uri.parse("content://mms"), arrayOf("_id"),
                    "m_type = 130 AND tr_id = ?", arrayOf(trId), null)?.use { c ->
                    while (c.moveToNext()) {
                        val nid = c.getLong(0)
                        db.messages().byTelephonyMms(nid)?.let { ph ->
                            db.messages().hardDelete(ph.id)
                            refreshConversation(ph.convoId)
                        }
                    }
                }
            } catch (_: Exception) {}
            // tap-to-download replaces the row IN PLACE (130 -> 132, same _id),
            // so the query above finds no leftover 130 row and the stub
            // survived. Match the stub by the transaction id encoded in its
            // body and delete it directly.
            try {
                val pat = "%" + trId + "%"
                for (cand in db.messages().messagesWithBodyLike(pat)) {
                    val info = MmsStub.decode(cand.body) ?: continue
                    if (info.transactionId == trId) {
                        db.messages().hardDelete(cand.id)
                        refreshConversation(cand.convoId)
                    }
                }
            } catch (_: Exception) {}
            // AND purge any leftover m_type=130 notification row for this
            // transaction from the telephony provider itself. If the platform
            // left it behind (download landed in a NEW 132 row rather than
            // updating 130 in place), the content observer's syncRecentFrom
            // Telephony re-ingested that orphan 130 row 2.5s later and the
            // "Tap to download" stub reappeared. Remove it at the source.
            try {
                resolver.query(Uri.parse("content://mms"), arrayOf("_id"),
                    "m_type = 130 AND tr_id = ?", arrayOf(trId), null)?.use { c ->
                    while (c.moveToNext()) {
                        val nid = c.getLong(0)
                        if (nid != mmsId) {
                            resolver.delete(Uri.parse("content://mms/$nid"), null, null)
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        // addresses
        val from = ArrayList<String>()
        val to = ArrayList<String>()
        try {
            resolver.query(
                Uri.parse("content://mms/$mmsId/addr"),
                arrayOf("address", "type"), null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    val addr = c.getString(0) ?: continue
                    if (addr.isBlank() || addr == "insert-address-token") continue
                    when (c.getInt(1)) {
                        137 -> from.add(addr)
                        151 -> to.add(addr)
                    }
                }
            }
        } catch (_: Exception) {}

        // GOOGLE VOICE GROUP ECHO: when a group includes a Google Voice number,
        // the GV relay re-broadcasts the sender's own message BACK to the sender.
        // It arrives as a normal incoming MMS whose From is THIS PHONE's number
        // and whose Message-ID is the m_id of the message we just sent (field
        // log 07-27: sent m_id=…0203 returned 2s later as tr_id=…020302, was
        // downloaded with From=own number, and the app then sent a read
        // receipt to ITSELF). Ingesting it created a phantom conversation
        // showing our own message as received — and replies to that phantom
        // went 1:1 to the GV number, echoing again. The real message already
        // lives in the group thread as our sent copy, so suppress the echo
        // entirely and delete the telephony row: that keeps the content
        // observer from re-ingesting it and the read-receipt scanner from
        // answering its rr=128 request. Detection is belt-and-suspenders:
        // Message-ID matching one of OUR sent rows is airtight; From being an
        // own number is the fallback for relays that rewrite the m_id. The
        // log line records which signal fired so field logs can tell us if
        // the fallback ever carries the load alone.
        if (!isMine) {
            logOwnNumbersSnapshotOnce()
            val echoByMid = try {
                var hit = false
                resolver.query(Uri.parse("content://mms"), arrayOf("m_id"),
                    "_id = ?", arrayOf(mmsId.toString()), null)?.use { c ->
                    if (c.moveToFirst()) {
                        val mid = c.getString(0)
                        if (!mid.isNullOrBlank()) {
                            resolver.query(Uri.parse("content://mms"), arrayOf("_id"),
                                "m_id = ? AND msg_box = " +
                                    Telephony.Mms.MESSAGE_BOX_SENT + " AND _id != ?",
                                arrayOf(mid, mmsId.toString()), null)?.use { sent ->
                                hit = sent.count > 0
                            }
                        }
                    }
                }
                hit
            } catch (_: Exception) { false }
            val echoByFrom = from.isNotEmpty() &&
                from.all { PhoneUtils.normalize(it) in ownNumbers }
            if (echoByMid) {
                // GRADUATED (post-0.9.99 field logs clean, pollution fixed):
                // an incoming MMS whose Message-ID matches OUR OWN sent row is
                // the relay handing our message back (Google Voice groups).
                // The message already exists as our sent copy — skip creating
                // a duplicate. NON-DESTRUCTIVE by hard rule: the provider row
                // stays; only its read-report request is neutralized so the
                // scanner never sends a read receipt to ourselves again.
                com.shomer.messages.util.DiagLog.log(
                    context, "mms-ingest",
                    "self-echo (m_id match) skipped tid=$mmsId — relay copy " +
                        "of our own send; provider row kept, rr neutralized"
                )
                try {
                    val cv = android.content.ContentValues(2).apply {
                        put("rr", 0); put("read", 1)
                    }
                    resolver.update(Uri.parse("content://mms/$mmsId"), cv, null, null)
                } catch (_: Exception) {}
                return@withContext null
            } else if (echoByFrom) {
                // From-is-own without an m_id match has never been observed on
                // a true echo in the field (the one time it fired alone, the
                // own-number set was polluted). Stays detection-only.
                com.shomer.messages.util.DiagLog.log(
                    context, "mms-ingest",
                    "self-echo candidate (from-only) tid=$mmsId " +
                        "from=${from.joinToString()} — detection only, ingesting"
                )
            }
        }

        // Participant rules (deterministic AND correct for 1:1):
        //   * received where the "to" side is just one number -> that one number is
        //     THIS PHONE, so the conversation is 1:1 with the sender. Keeping our own
        //     number here created a phantom 2-person "group" per contact, splitting
        //     picture messages away from the SMS thread.
        //   * received with 2+ other recipients -> a real group: sender + the others
        //     (minus our own number when the SIM reports it; when it doesn't, keeping
        //     it is still deterministic, so the group stays ONE conversation).
        // NO learning here. Own numbers used to be learned from every
        // non-inbox row's From — but rows written by a previous SMS app, a
        // restore's own-number guess, or carrier oddities put OTHER PEOPLE'S
        // numbers there. Field log 07-29: learned contained a group member,
        // the dry-run echo detector flagged their real incoming message as
        // "self", and participant math split their group into 1:1 threads.
        // Learning now happens only where the number is authoritative: the
        // send path (we computed the From ourselves) and the import-time
        // majority vote across all sent rows.
        val participants = if (isMine) {
            to.filter { PhoneUtils.normalize(it) !in ownNumbers }.ifEmpty { to }.ifEmpty { from }
        } else {
            val fromKeys = from.map { PhoneUtils.normalize(it) }.toSet()
            val others = to.filter { PhoneUtils.normalize(it) !in fromKeys }
                .distinctBy { PhoneUtils.normalize(it) }
            val othersMinusOwn = others.filter { PhoneUtils.normalize(it) !in ownNumbers }
            when {
                others.size <= 1 -> from                       // 1:1 — the lone "to" is us
                othersMinusOwn.size == 1 -> from + othersMinusOwn // group of 2 + us, own known
                else -> from + othersMinusOwn.ifEmpty { others }
            }
        }.ifEmpty { listOf("Unknown") }

        if (!isMine && from.firstOrNull()?.let { isNumberBlocked(it) } == true) {
            logIngestDrop(mmsId, "blocked-number")
            return@withContext null
        }

        // parts
        var bodyText = ""
        val binaryParts = ArrayList<RawPart>()
        try {
            resolver.query(
                Uri.parse("content://mms/part"),
                arrayOf("_id", "ct", "text", "name", "cl"),
                "mid = ?", arrayOf(mmsId.toString()), null
            )?.use { c ->
                while (c.moveToNext()) {
                    val pid = c.getLong(0)
                    val ct = c.getString(1) ?: "application/octet-stream"
                    val text = c.getString(2)
                    val name = c.getString(3) ?: c.getString(4) ?: "part_$pid"
                    when {
                        MmsContentPolicy.partKind(ct) == "text/plain" -> {
                            // large text parts store their content in the part file,
                            // leaving the text column null — read the file in that case
                            val t = text?.takeIf { it.isNotEmpty() } ?: try {
                                resolver.openInputStream(Uri.parse("content://mms/part/$pid"))
                                    ?.use { it.readBytes().toString(Charsets.UTF_8) }
                            } catch (_: Exception) { null }
                            if (!t.isNullOrBlank()) bodyText =
                                if (bodyText.isBlank()) t else bodyText + "\n" + t
                        }
                        MmsContentPolicy.partKind(ct) == "application/smil" -> { /* layout description, skip */ }
                        else -> binaryParts.add(RawPart(pid, ct, name, null))
                    }
                }
            }
        } catch (_: Exception) {}

        // messages sent as "subject only" (or subject + attachment) showed up blank:
        // fold the subject into the body text
        val subject = mmsSubject(mmsId)
        if (subject.isNotBlank() && !bodyText.contains(subject)) {
            bodyText = if (bodyText.isBlank()) subject else subject + "\n" + bodyText
        }
        if (notDownloaded && bodyText.isBlank()) {
            // second line of defence: the notification-ind skip above should
            // already have returned, so reaching here with auto-download ON
            // means another path ingested the stub. Log it and refuse to
            // create the phantom message.
            if (Prefs.get(context).autoDownloadMms) {
                com.shomer.messages.util.DiagLog.log(
                    context, "mms-ingest",
                    "STUB SUPPRESSED: m_type=130 reached ingest with auto-download ON " +
                        "(mmsId=$mmsId tr_id=$trId) — not creating placeholder"
                )
                return@withContext null
            }
            // Build a tappable download stub. The location + tr_id + subId are
            // stashed in the body behind a marker the adapter recognizes and
            // renders as a "Download" button; on tap we fetch, and the arriving
            // m_type=132 copy replaces this row (matched by tr_id, above).
            var loc: String? = null
            try {
                context.contentResolver.query(
                    Uri.parse("content://mms"), arrayOf("ct_l"),
                    "_id = ?", arrayOf(mmsId.toString()), null
                )?.use { c -> if (c.moveToFirst()) loc = c.getString(0) }
            } catch (_: Exception) {}
            var stubSub = -1
            try {
                context.contentResolver.query(
                    Uri.parse("content://mms"), arrayOf("sub_id"),
                    "_id = ?", arrayOf(mmsId.toString()), null
                )?.use { c -> if (c.moveToFirst()) stubSub = c.getInt(0) }
            } catch (_: Exception) {}
            bodyText = MmsStub.encode(loc ?: "", trId ?: "", stubSub)
        }

        val convo = if (participants == listOf("Unknown")) unresolvedMmsConversation(mmsId)
            else getOrCreateConversation(participants)
        val blocked = !isMine && matchesKeyword(bodyText, from.firstOrNull() ?: "")
        val senderAddress = if (isMine) participants.joinToString("|") else (from.firstOrNull() ?: "Unknown")
        // honest status from the actual message box — outgoing rows were all
        // labeled "sent" before, even ones sitting in outbox or marked failed
        if (msgBox == Telephony.Mms.MESSAGE_BOX_DRAFTS) return@withContext null
        val status = when {
            !isMine -> MsgStatus.RECEIVED
            msgBox == 5 /* MESSAGE_BOX_FAILED */ -> MsgStatus.FAILED
            msgBox == Telephony.Mms.MESSAGE_BOX_OUTBOX ->
                // a fresh outbox row is mid-send; an old one is a stuck failure
                if (System.currentTimeMillis() - dateMs < 10 * 60 * 1000) MsgStatus.SENDING
                else MsgStatus.FAILED
            else -> MsgStatus.SENT
        }

        // RECONCILIATION — the root of the outgoing-MMS duplicates: our app row is
        // created at send time with no telephony id, and the engine persists the
        // telephony row moments later. The content observer then saw a telephony
        // row it "didn't know" and ingested a second copy. If an unlinked outgoing
        // app row matches this telephony row (same conversation, close in time,
        // same text), LINK them instead of inserting a doppelgänger.
        if (isMine) {
            com.shomer.messages.util.DiagLog.log(
                context, "mms-ingest", "outgoing store row tid=$mmsId box=$msgBox reached ingest"
            )
            val candidates = db.messages().unlinkedOutgoing(
                convo.id, true, dateMs - 120_000, dateMs + 120_000
            )
            val match = candidates
                .filter { it.body.trim() == bodyText.trim() || (it.body.isBlank() && bodyText.isBlank()) }
                .minByOrNull { kotlin.math.abs(it.date - dateMs) }
            if (match != null) {
                db.messages().setTelephonyId(match.id, mmsId, true)
                // upgrade status only in the honest directions
                if (status == MsgStatus.SENT && match.status in
                    listOf(MsgStatus.SENDING, MsgStatus.FAILED)
                ) {
                    setStatusRespectingCancel(match.id, MsgStatus.SENT)
                } else if (status == MsgStatus.FAILED && match.status == MsgStatus.SENDING) {
                    setStatusRespectingCancel(match.id, MsgStatus.FAILED)
                }
                refreshConversation(match.convoId)
                ChangeBus.ping()
                return@withContext null
            }
        }
        // the same incoming MMS delivered twice under two
        // provider rows (carrier re-push with a new transaction id, common
        // for group MMS). Same Message-ID = same message; without one, the
        // same sender + same text in the same conversation seconds apart.
        // Non-destructive: the provider row stays, only our second copy is
        // not made.
        if (!isMine) {
            var mid: String? = null
            try {
                resolver.query(Uri.parse("content://mms"), arrayOf("m_id"),
                    "_id = ?", arrayOf(mmsId.toString()), null)?.use { c ->
                    if (c.moveToFirst()) mid = c.getString(0)
                }
            } catch (_: Exception) {}
            var dupOf = 0L
            if (!mid.isNullOrBlank()) {
                try {
                    resolver.query(Uri.parse("content://mms"), arrayOf("_id"),
                        "m_id = ? AND _id != ? AND msg_box = ${Telephony.Mms.MESSAGE_BOX_INBOX}",
                        arrayOf(mid, mmsId.toString()), null)?.use { c ->
                        while (dupOf == 0L && c.moveToNext()) {
                            val other = db.messages().byTelephonyMms(c.getLong(0))
                            if (other != null && !MmsStub.isStub(other.body)) dupOf = other.id
                        }
                    }
                } catch (_: Exception) {}
            }
            if (dupOf == 0L && bodyText.isNotBlank() &&
                db.messages().existsSimilarFrom(convo.id, senderAddress, bodyText, dateMs - 10_000, dateMs + 10_000)) {
                dupOf = -1L
            }
            if (dupOf != 0L) {
                com.shomer.messages.util.DiagLog.log(
                    context, "mms-ingest",
                    "duplicate incoming MMS tid=$mmsId m_id=$mid (same as msg=$dupOf) — not added again")
                return@withContext null
            }
        }
        // received MMS start unread; our own sent MMS are read
        val fixed = MessageEntity(
            convoId = convo.id, address = senderAddress, body = bodyText, date = dateMs,
            isMine = isMine, status = status, read = isMine,
            isMms = true, blockedByKeyword = blocked,
            telephonyId = mmsId, telephonyIsMms = true
        )
        val id = db.messages().insert(fixed)
        if (!isMine) {
            com.shomer.messages.util.DiagLog.log(
                context, "mms-ingest",
                "ingested tid=$mmsId mtype=$mType msg=$id convo=${convo.id} " +
                    "from=${from.joinToString()} to=${to.size} " +
                    "participants=${participants.size}"
            )
        }

        copyMmsBinaryParts(id, binaryParts)

        if (!bulk && !fixed.isMine) com.shomer.messages.ui.IncomingArrivals.record(context)
        extractElements(id, bodyText)
        // bulk import (restore / re-import): the per-chat summary is done ONCE
        // per chat at the end, and the screens are pinged once — doing it per
        // message made every open screen reload on each MMS
        if (!bulk) {
            refreshConversation(convo.id)
            ChangeBus.ping()
        }
        return@withContext Pair(fixed.copy(id = id), convo)
    }

    private data class RawPart(val id: Long, val ct: String, val name: String, val text: String?)
    private suspend fun copyMmsBinaryParts(id: Long, binaryParts: List<RawPart>): Int {
        val resolver = context.contentResolver
        // copy binary parts into app storage for instant loading
        var copied = 0
        val existing = db.parts().byMessage(id)
        // Restored/app-composed attachments without provider-part IDs cannot
        // safely be matched. Preserve them rather than adding guessed duplicates.
        if (existing.any { !MmsContentPolicy.managedPart(File(it.filePath).name, id) }) return 0
        val dir = File(context.filesDir, "parts").apply { mkdirs() }
        for (p in binaryParts) {
            try {
                val prefix = "m${id}_p${p.id}"
                val old = existing.firstOrNull { MmsContentPolicy.copiedPart(File(it.filePath).name, id, p.id) }
                if (old != null && File(old.filePath).let { it.isFile && it.length() > 0L }) continue
                val ext = extensionFor(p.ct, p.name)
                // Never overwrite an old attachment while repairing late content.
                val base = File(dir, "$prefix$ext")
                val outFile = if (base.exists()) File(dir, "${prefix}_repair${System.nanoTime()}$ext") else base
                // One app-owned, unreferenced staging file per provider part.
                // Failed reads cannot expose partial attachments or accumulate
                // a new orphan on every observer retry; completed old files stay.
                val pending = File(dir, ".${prefix}.pending")
                val input = resolver.openInputStream(Uri.parse("content://mms/part/${p.id}")) ?: continue
                input.use { stream -> pending.outputStream().use { output -> stream.copyTo(output) } }
                if (pending.length() <= 0L || !pending.renameTo(outFile)) continue
                if (outFile.exists() && outFile.length() > 0) {
                    // trust the bytes over the carrier's label for audio parts
                    var finalFile = outFile
                    var finalMime = p.ct
                    val nameLc = (p.name ?: "").lowercase()
                    val looksAudio = p.ct.startsWith("audio", ignoreCase = true) ||
                        p.ct.contains("octet", ignoreCase = true) ||
                        p.ct.contains("qcelp", ignoreCase = true) ||
                        p.ct.contains("qcp", ignoreCase = true) ||
                        nameLc.endsWith(".qcp") || nameLc.endsWith(".amr") ||
                        nameLc.endsWith(".3gp") || nameLc.endsWith(".dat")
                    if (looksAudio) {
                        val sniffed = com.shomer.messages.util.AudioSniff.sniff(outFile)
                        com.shomer.messages.util.DiagLog.log(
                            context, "mms-part",
                            "audio candidate: declared=${p.ct} name=${p.name} " +
                                "magic=${com.shomer.messages.util.AudioSniff.magicHex(outFile)} " +
                                "sniff=${sniffed?.second ?: "none"}"
                        )
                        if (sniffed != null) {
                            val (sExt, sMime) = sniffed
                            com.shomer.messages.util.DiagLog.log(
                                context, "mms-part",
                                "audio sniff: declared=${p.ct} actual=$sMime"
                            )
                            if (!outFile.name.endsWith(sExt, ignoreCase = true)) {
                                val renamed = File(dir, outFile.nameWithoutExtension + sExt)
                                if (outFile.renameTo(renamed)) finalFile = renamed
                            }
                            finalMime = sMime
                        }
                    }
                    val dims = imageDims(finalMime, finalFile.absolutePath)
                    if (old == null) {
                        db.parts().insert(PartEntity(messageId = id, mimeType = finalMime,
                            filePath = finalFile.absolutePath, fileName = p.name, size = finalFile.length(),
                            width = dims.first, height = dims.second))
                    } else {
                        db.parts().updateFile(old.id, finalFile.absolutePath, finalMime, p.name, finalFile.length())
                        db.parts().setDims(old.id, dims.first, dims.second)
                    }
                    copied++
                }
            } catch (_: Exception) {}
        }

        return copied
    }

    /** Reconcile the SAME provider row after late address/part writes. No new
     * message, network operation, deletion, arbitrary merge or thread guessing. */
    private suspend fun healExistingMms(existing: MessageEntity, mmsId: Long) {
        val resolver = context.contentResolver
        var threadId = 0L
        val type = try { resolver.query(Uri.parse("content://mms/$mmsId"), arrayOf("m_type","thread_id"),null,null,null)?.use {
            if (it.moveToFirst()) { threadId = it.getLong(1); it.getInt(0) } else 0
        } ?: 0 } catch (_: Exception) { 0 }
        if (!MmsContentPolicy.payloadType(type)) return // notification/protocol/incomplete header retained unchanged
        var changed = false
        if (existing.body.isBlank() || MmsStub.isStub(existing.body)) {
            val body = mmsBodyFor(mmsId)
            if (body.isNotBlank() || MmsStub.isStub(existing.body)) {
                db.messages().updateBody(existing.id, body)
                if (body.isNotBlank()) extractElements(existing.id, body)
                changed = true
            }
        }
        val parts = ArrayList<RawPart>()
        if (!existing.isMine) try { resolver.query(Uri.parse("content://mms/part"),arrayOf("_id","ct","name","cl"),"mid = ?",arrayOf(mmsId.toString()),"_id ASC")?.use { c ->
            while (c.moveToNext()) {
                val ct = c.getString(1).orEmpty()
                if (MmsContentPolicy.partKind(ct) !in listOf("application/smil","text/plain"))
                    parts.add(RawPart(c.getLong(0),ct,c.getString(2) ?: c.getString(3) ?: "part_${c.getLong(0)}",null))
            }
        } } catch (_: Exception) {}
        if (copyMmsBinaryParts(existing.id, parts) > 0) changed = true
        var destination = existing.convoId
        val unresolvedConvo = db.conversations().byId(existing.convoId)?.addressList()?.all { MmsContentPolicy.unresolved(it) } == true
        if (!existing.isMine && (MmsContentPolicy.unresolved(existing.address) || unresolvedConvo)) {
            val from = ArrayList<String>(); val to = ArrayList<String>()
            try { resolver.query(Uri.parse("content://mms/$mmsId/addr"),arrayOf("address","type"),null,null,null)?.use { c ->
                while (c.moveToNext()) {
                    val address = c.getString(0).orEmpty()
                    when (c.getInt(1)) { 137 -> from.add(address); 151 -> to.add(address); 130 -> to.add(address) }
                }
            } } catch (_: Exception) {}
            val sender = MmsContentPolicy.verifiedSender(from)
            val verified = MmsContentPolicy.verifiedOneToOne(from, to, nativeThreadRecipients(threadId))
            if (verified != null && unresolvedConvo) destination = getOrCreateConversation(listOf(verified)).id
            if (sender != null && (existing.address != sender || destination != existing.convoId)) {
                db.messages().repairMmsSender(existing.id, sender, destination)
                changed = true
            }
        }
        if (!changed && MmsContentPolicy.emptyContent(true, existing.body, db.parts().byMessage(existing.id).size) &&
            db.conversations().byId(existing.convoId)?.snippet == "MMS") changed = true
        if (changed) {
            refreshConversation(existing.convoId, allowTrim = false)
            if (destination != existing.convoId) refreshConversation(destination, allowTrim = false)
            ChangeBus.ping()
        }
    }

    private fun nativeThreadRecipients(threadId: Long): List<String> {
        if (threadId <= 0) return emptyList()
        return try {
            val resolver = context.contentResolver
            val ids = resolver.query(Uri.parse("content://mms-sms/conversations?simple=true"),
                arrayOf("recipient_ids"),"_id = ?",arrayOf(threadId.toString()),null)?.use {
                if (it.moveToFirst()) {
                    val tokens = it.getString(0).orEmpty().trim().split(Regex("\\s+")).filter { token -> token.isNotBlank() }
                    val parsed = tokens.map { token -> token.toLongOrNull()?.takeIf { n -> n > 0 } }
                    if (parsed.any { value -> value == null }) emptyList() else parsed.filterNotNull()
                } else emptyList()
            }.orEmpty()
            ids.map { id -> resolver.query(Uri.parse("content://mms-sms/canonical-address/$id"),arrayOf("address"),null,null,null)?.use {
                if (it.moveToFirst()) it.getString(0).orEmpty() else ""
            }.orEmpty() }.takeIf { list -> list.size == ids.size && list.none { it.isBlank() } }.orEmpty()
        } catch (_: Exception) { emptyList() }
    }

    private suspend fun unresolvedMmsConversation(providerId: Long): ConversationEntity = convoMutex.withLock {
        val key = MmsContentPolicy.unresolvedKey(providerId)
        db.conversations().byKey(key)?.let { return@withLock it }
        val convo = ConversationEntity(convoKey = key, addresses = "Unknown")
        val id = db.conversations().insert(convo)
        convo.copy(id = id)
    }

    private fun extensionFor(mime: String, name: String): String {
        // sender-supplied filename extension first, then the mime map — which
        // now covers mp3/ogg/wav/etc instead of dumping them to ".bin"
        val fromName = name.substringAfterLast('.', "")
        if (fromName.isNotBlank() && fromName.length <= 4) return ".$fromName"
        return com.shomer.messages.util.MimeExt.forMime(mime)
    }

    /** Audio the phone can actually decode: anything except the carrier's
     *  legacy QCELP conversion. */
    private fun playableAudioMime(mime: String?): Boolean {
        val m = (mime ?: "").lowercase()
        if (!m.startsWith("audio")) return false
        return !m.contains("qcelp") && !m.contains("qcp") && !m.contains("evrc")
    }

    /** Does this not-yet-ingested system MMS row carry playable audio? */
    private fun copyHasPlayableAudio(mmsId: Long): Boolean {
        var sawAudio = false
        var sawPlayable = false
        try {
            context.contentResolver.query(
                Uri.parse("content://mms/part"), arrayOf("ct"),
                "mid = ?", arrayOf(mmsId.toString()), null
            )?.use { c ->
                while (c.moveToNext()) {
                    val ct = c.getString(0)
                    if ((ct ?: "").startsWith("audio", ignoreCase = true)) {
                        sawAudio = true
                        if (playableAudioMime(ct)) sawPlayable = true
                    }
                }
            }
        } catch (_: Exception) {}
        return sawAudio && sawPlayable
    }

    /** Does the stored message have playable audio? (false when its only
     *  audio part is the undecodable carrier conversion) */
    private suspend fun messageHasPlayableAudio(messageId: Long): Boolean {
        if (messageId <= 0L) return false
        return try {
            val parts = db.parts().byMessage(messageId)
            val audio = parts.filter { (it.mimeType).startsWith("audio", ignoreCase = true) }
            audio.isNotEmpty() && audio.any { playableAudioMime(it.mimeType) }
        } catch (_: Exception) { false }
    }

    /** One-time cleanup: phantom "not downloaded" rows created by older builds
     *  survive in the database even after the code stopped making them. */
    suspend fun purgePhantomPlaceholders(): Int {
        if (!Prefs.get(context).autoDownloadMms) return 0
        val placeholder = context.getString(
            com.shomer.messages.R.string.mms_not_downloaded)
        var removed = 0
        try {
            for (m in db.messages().placeholderMms(placeholder)) {
                if (db.parts().byMessage(m.id).isEmpty()) {
                    deleteMessage(m.id)
                    removed++
                }
            }
        } catch (_: Exception) {}
        if (removed > 0) {
            com.shomer.messages.util.DiagLog.log(
                context, "mms-ingest", "purged $removed phantom placeholder message(s)"
            )
        }
        return removed
    }

    // ============================== Keywords / blocking ==============================

    /** Literal substring matching (never regex), so keywords with symbols —
     *  "example-web.com", "$5", "1-800" — match exactly as typed. Each keyword
     *  carries its own sender scope and case sensitivity. */
    private suspend fun matchesKeyword(body: String, senderAddress: String): Boolean {
        if (body.isBlank()) return false
        for (kw in db.keywords().all()) {
            if (kw.keyword.isBlank()) continue
            val textHit = body.contains(kw.keyword, ignoreCase = !kw.caseSensitive)
            if (!textHit) continue
            // numbers list: for mode 3 it's the BLOCK list; for every other
            // mode it's an ALLOW list layered on top (never block these
            // senders). Legacy mode 2 rows behave identically to mode 0.
            val allowListed = kw.mode != 3 && senderListed(senderAddress, kw.numbers)
            val applies = when (kw.mode) {
                1 -> !isKnownContact(senderAddress) && !allowListed
                3 -> senderListed(senderAddress, kw.numbers)
                else -> !allowListed
            }
            if (applies) return true
        }
        return false
    }

    private suspend fun isKnownContact(address: String): Boolean {
        if (address.isBlank()) return false
        return try {
            db.contactNames().byKey(PhoneUtils.normalize(address)) != null
        } catch (_: Exception) { false }
    }

    private fun senderListed(address: String, numbers: String): Boolean {
        if (address.isBlank() || numbers.isBlank()) return false
        val addrNorm = PhoneUtils.normalize(address)
        return numbers.split(',', ';', '\n').map { it.trim() }.filter { it.isNotBlank() }
            .any { entry ->
                if (entry.contains("@") || address.contains("@")) {
                    entry.equals(address, ignoreCase = true)
                } else {
                    val eNorm = PhoneUtils.normalize(entry)
                    eNorm == addrNorm ||
                        (eNorm.length >= 7 && addrNorm.endsWith(eNorm.takeLast(7))) ||
                        (addrNorm.length >= 7 && eNorm.endsWith(addrNorm.takeLast(7)))
                }
            }
    }

    fun isNumberBlocked(address: String): Boolean {
        val norm = PhoneUtils.normalize(address)
        if (Prefs.get(context).blockedNumbers.any { PhoneUtils.normalize(it) == norm }) return true
        if (Build.VERSION.SDK_INT < 24) return false
        return try {
            android.provider.BlockedNumberContract.isBlocked(context, address)
        } catch (_: Exception) { false }
    }

    /** Block a number. Writes to the system blocked-number store when it will
     *  accept us, and always records it in our own list so blocking still
     *  works where the provider refuses (stripped ROMs, secondary users).
     *  Returns true if the system store took it. */
    suspend fun blockNumber(address: String): Boolean = withContext(Dispatchers.IO) {
        val prefs = Prefs.get(context)
        prefs.blockedNumbers = prefs.blockedNumbers + address
        var systemOk = false
        if (Build.VERSION.SDK_INT >= 24) {
            try {
                if (android.provider.BlockedNumberContract
                        .canCurrentUserBlockNumbers(context)
                ) {
                    val values = android.content.ContentValues().apply {
                        put(
                            android.provider.BlockedNumberContract.BlockedNumbers
                                .COLUMN_ORIGINAL_NUMBER, address
                        )
                    }
                    context.contentResolver.insert(
                        android.provider.BlockedNumberContract.BlockedNumbers.CONTENT_URI,
                        values
                    )
                    systemOk = true
                }
            } catch (e: Exception) {
                com.shomer.messages.util.DiagLog.log(
                    context, "block", "system block failed for $address: ${e.message}"
                )
            }
        }
        com.shomer.messages.util.DiagLog.log(
            context, "block", "blocked $address (system=$systemOk, local=yes)"
        )
        ChangeBus.ping()
        return@withContext systemOk
    }

    suspend fun unblockNumber(address: String) = withContext(Dispatchers.IO) {
        val prefs = Prefs.get(context)
        val norm = PhoneUtils.normalize(address)
        prefs.blockedNumbers = prefs.blockedNumbers
            .filterNot { PhoneUtils.normalize(it) == norm }.toSet()
        if (Build.VERSION.SDK_INT >= 24) {
            try {
                context.contentResolver.delete(
                    android.provider.BlockedNumberContract.BlockedNumbers.CONTENT_URI,
                    android.provider.BlockedNumberContract.BlockedNumbers
                        .COLUMN_ORIGINAL_NUMBER + " = ?",
                    arrayOf(address)
                )
            } catch (_: Exception) {}
        }
        ChangeBus.ping()
    }

    // ============================== Elements ==============================

    suspend fun extractElements(messageId: Long, body: String) {
        try {
            db.elements().deleteByMessage(messageId)
            val items = ElementExtractor.extract(messageId, body)
            if (items.isNotEmpty()) db.elements().insertAll(items)
            db.messages().markExtracted(messageId)
        } catch (_: Exception) {}
    }

    /** Batch pass for imported / legacy messages. Runs in small chunks until done. */
    fun runElementBacklog() {
        scope.launch {
            try {
                while (db.messages().extractionBacklog() > 0) {
                    val chunk = db.messages().needingExtraction(200)
                    if (chunk.isEmpty()) break
                    for (m in chunk) extractElements(m.id, m.body)
                }
            } catch (_: Exception) {}
        }
    }

    // ============================== Sending ==============================

    /** Outgoing recipient list for a conversation: the participants MINUS this
     *  phone's own number(s). Groups derived from received messages keep the
     *  own number as a participant (deterministic threading on SIMs that
     *  don't report a line number) — but SENDING to yourself makes the
     *  carrier hand your own message back, and it put the own number into the
     *  per-recipient status map (user report 07-29: "the sender's number
     *  shows in message details"). Mirrors the engine's EXCLUDE_MY_NUMBER
     *  recipient handling. Falls back to the raw list if filtering would
     *  empty it (a self-conversation stays sendable). */
    private fun sendTargets(convo: ConversationEntity): List<String> =
        convo.addressList().let { all ->
            all.filter { PhoneUtils.normalize(it) !in ownNumbers }.ifEmpty { all }
        }

    private fun textUsesMms(text: String, addresses: List<String>, convo: ConversationEntity): Boolean {
        val segments = runCatching { smsManagerFor(context, -1).divideMessage(text)?.size ?: 1 }
            .getOrDefault(1)
        return DispatchPolicy.wantsMms(addresses, segments,
            com.shomer.messages.util.CarrierMms.smsToMmsThreshold(context),
            convo.isGroup && convo.groupMode == GroupMode.GROUP_MMS)
    }

    /** Send text to a conversation, honoring its group mode. Returns our message id. */
    suspend fun sendText(convoId: Long, text: String): Long? {
        outgoingRecovery.await()
        val convo = db.conversations().byId(convoId) ?: return null
        // the notes chat never sends — Send just saves the note
        if (NotesChat.isNotes(convo)) return saveNote(convoId, text)
        val addresses = sendTargets(convo)
        if (addresses.isEmpty() || text.isBlank()) return null

        val asGroupMms = textUsesMms(text, addresses, convo)
        val now = System.currentTimeMillis()
        // every GROUP send gets the per-recipient map — group-MMS included,
        // so its details list recipients and its meta line can count
        // "Delivered to N · Read by N" exactly like broadcast
        val initialStatuses =
            if (convo.isGroup)
                addresses.joinToString(",") { "${PhoneUtils.normalize(it)}=${MsgStatus.SENDING}" }
            else ""
        val msg = MessageEntity(
            convoId = convoId, address = addresses.joinToString("|"), body = text, date = now,
            isMine = true, status = MsgStatus.SENDING, isMms = asGroupMms,
            dispatchMode = convo.groupMode, recipientStatuses = initialStatuses
        )
        val id = db.messages().insert(msg)
        if (asGroupMms) {
            Sender.sendMms(context, id, text, addresses, emptyList())
        } else {
            Sender.sendSmsToAll(context, id, text, addresses)
        }
        scope.launch {
            extractElements(id, text)
            refreshAndPing(convoId)
        }
        return id
    }

    /** Send an MMS with one or more attachments (single recipient or group-MMS). */
    suspend fun sendAttachment(
        convoId: Long, text: String, attachments: List<Triple<String, String, String>>
    ): Long? {
        outgoingRecovery.await()
        val convo = db.conversations().byId(convoId) ?: return null
        // notes chat: attachments are kept on the phone with the note —
        // never sent, never shrunk, no MMS size limit
        if (NotesChat.isNotes(convo)) return saveNote(convoId, text, attachments)
        val addresses = sendTargets(convo)
        if (addresses.isEmpty() || attachments.isEmpty()) return null
        // ONE limit everywhere: the compressor and the sender now agree on
        // the same number (the 08-09 field failure was a hit target the
        // sender still refused)
        val headroom = com.shomer.messages.util.VideoCompressor
            .targetBytes(context)
        val needsCompress = attachments.any { (path, mime, _) ->
            mime.startsWith("video/") &&
                File(path).let { it.exists() && it.length() > headroom }
        }
        // a clip too long to EVER fit gets a clear refusal up front, not a
        // doomed transcode ("carriers have a max video length" — effectively
        // yes: the length that fits the byte cap at minimum quality)
        if (needsCompress) {
            val tooLong = attachments.firstOrNull { (path, mime, _) ->
                mime.startsWith("video/") && try {
                    val r = android.media.MediaMetadataRetriever()
                    r.setDataSource(path)
                    val ms = r.extractMetadata(
                        android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                    )?.toLongOrNull() ?: 0L
                    r.release()
                    ms / 1000 > com.shomer.messages.util.VideoCompressor
                        .maxDurationSec(headroom)
                } catch (_: Exception) { false }
            }
            if (tooLong != null) {
                val maxS = com.shomer.messages.util.VideoCompressor
                    .maxDurationSec(headroom)
                com.shomer.messages.util.DiagLog.log(
                    context, "video-compress", "refused before send: clip over ~${maxS}s"
                )
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    com.shomer.messages.ui.DsmsToast.makeText(
                        context,
                        context.getString(
                            com.shomer.messages.R.string.video_too_long, maxS),
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
                return null
            }
        }
        // the message appears IMMEDIATELY — as "Compressing…" when a video
        // needs shrinking — instead of the app looking dead until the
        // transcode finishes (user report). And the whole prep runs on IO:
        // the 08-09 log caught the transcoder blocking the MAIN thread for
        // 8 s (STALL stack straight through MediaCodec).
        val now = System.currentTimeMillis()
        val msg = MessageEntity(
            convoId = convoId, address = addresses.joinToString("|"), body = text, date = now,
            isMine = true,
            status = if (needsCompress) MsgStatus.COMPRESSING else MsgStatus.SENDING,
            isMms = true, dispatchMode = convo.groupMode,
            recipientStatuses = if (convo.isGroup)
                addresses.joinToString(",") { "${PhoneUtils.normalize(it)}=${MsgStatus.SENDING}" }
            else ""
        )
        val preparedParts = withContext(Dispatchers.IO) {
            attachments.map { (path, mime, name) ->
                val dims = imageDims(mime, path)
                PartEntity(messageId = 0, mimeType = mime, filePath = path,
                    fileName = name, size = File(path).length(), width = dims.first, height = dims.second)
            }
        }
        val partIds = HashMap<String, Long>()
        val id = db.withTransaction {
            val messageId = db.messages().insert(msg)
            for (part in preparedParts) {
                partIds[part.filePath] = db.parts().insert(part.copy(messageId = messageId))
            }
            messageId
        }
        // The durable queue owns these files now. Opening another screen must
        // not cancel the prepared send after the draft was accepted.
        scope.launch {
            refreshAndPing(convoId)
            // videos over the carrier ceiling go through the compression
            // engine; a failed compression keeps the original path so nothing
            // that used to send can break (engine logs every step)
            val prepared = attachments.map { a ->
                val (path, mime, name) = a
                if (mime.startsWith("video/")) {
                    val f = java.io.File(path)
                    if (f.exists() && f.length() > headroom) {
                        com.shomer.messages.util.VideoCompressor
                            .compress(context, f, headroom)
                            ?.let { compressed ->
                                val durable = runCatching {
                                    val dir = File(context.filesDir, "parts").apply { mkdirs() }
                                    val destination = File.createTempFile("compressed_", ".mp4", dir)
                                    try {
                                        if (!compressed.renameTo(destination)) {
                                            compressed.copyTo(destination, overwrite = true)
                                        }
                                        destination
                                    } catch (e: Exception) {
                                        destination.delete()
                                        throw e
                                    }
                                }.getOrNull()
                                compressed.delete()
                                durable?.let { Triple(it.absolutePath, "video/mp4",
                                    name.substringBeforeLast('.', name) + ".mp4") }
                            }
                            ?: a
                    } else a
                } else a
            }
            // swap in the compressed files where compression happened
            attachments.forEachIndexed { i, (origPath, _, _) ->
                val (newPath, newMime, newName) = prepared[i]
                if (newPath != origPath) {
                    partIds[origPath]?.let { pid ->
                        db.parts().updateFile(pid, newPath, newMime, newName,
                            File(newPath).length())
                    }
                }
            }
            if (text.isNotBlank()) extractElements(id, text)
            if (needsCompress && db.messages().finishCompression(id) == 0) return@launch
            refreshConversation(convoId)
            ChangeBus.ping()
            // the SENDER gets the PREPARED list — the 08-09 log shows the
            // refusal sizing the ORIGINAL 26 MB file while the compressed
            // 1.1 MB result sat unused
            Sender.sendMms(context, id, text, addresses, prepared)
        }
        return id
    }

    // Do not resubmit anything across process death. Android may already own
    // a carrier send, even if no callback reached us before the restart.
    private val outgoingRecovery by lazy {
        scope.async {
            var after = 0L
            while (true) {
                val batch = db.messages().recoveringOutgoing(after)
                if (batch.isEmpty()) break
                for (m in batch) {
                    recoverOutgoingMessage(m.id)
                    after = m.id
                }
            }
        }
    }

    fun recoverInterruptedSends() {
        scope.launch { outgoingRecovery.await() }
    }

    private suspend fun recoverOutgoingMessage(id: Long) {
        val recovered = db.withTransaction {
            val m = db.messages().byId(id) ?: return@withTransaction null
            if (m.status !in listOf(MsgStatus.SENDING, MsgStatus.COMPRESSING) || m.deletedAt != null) {
                return@withTransaction null
            }
            val dao = db.dispatches()
            val rows = dao.forMessage(id)
            val active = rows.filter { it.token == m.dispatchToken }
            for (row in active) {
                val (sent, state) = DispatchPolicy.recoverPending(row.sent, row.handoffState)
                if (sent != row.sent || state != row.handoffState) dao.put(row.copy(sent = sent, handoffState = state))
            }
            val states = dao.forMessage(id).associate { it.target to dispatchStatus(it) }
            val status = when {
                m.dispatchToken == "legacy" || (active.isEmpty() && m.dispatchToken.isNotEmpty()) ->
                    MsgStatus.SEND_UNCONFIRMED
                rows.isEmpty() -> MsgStatus.SEND_INTERRUPTED
                else -> DispatchPolicy.aggregate(states.values)
            }
            if (db.messages().finishOutgoingRecovery(id, m.dispatchToken, status,
                    withDispatchStatuses(m, states, missingStatus = status)) == 0) null else m.convoId
        } ?: return
        refreshAndPing(recovered)
    }

    internal suspend fun markDispatchHandoff(messageId: Long, target: String, token: String): Boolean =
        db.withTransaction {
            val m = db.messages().byId(messageId) ?: return@withTransaction false
            if (m.deletedAt != null || m.status != MsgStatus.SENDING || m.dispatchToken != token) {
                return@withTransaction false
            }
            db.dispatches().startHandoff(messageId, target, token) == 1
        }

    private fun dispatchStatus(row: OutgoingDispatch): Int =
        DispatchPolicy.dispatchStatus(row.sent, row.delivered, row.handoffState)

    private fun withDispatchStatuses(m: MessageEntity, states: Map<String, Int>, missingStatus: Int? = null): String {
        if (m.recipientStatuses.isBlank()) return ""
        val map = parseStatuses(m.recipientStatuses).toMutableMap()
        val verified = setOf(MsgStatus.DELIVERED, MsgStatus.READ_BY_RECIPIENT)
        for (line in m.recipientStatuses.split(',')) {
            when (line.substringAfterLast('=')) {
                "R" -> map[line.substringBeforeLast('=')] = MsgStatus.READ_BY_RECIPIENT
                "D" -> map[line.substringBeforeLast('=')] = MsgStatus.DELIVERED
            }
        }
        for ((recipient, status) in states) {
            if (recipient.isEmpty()) {
                for ((key, old) in map.toMap()) if (old !in verified) map[key] = status
            } else {
                val key = PhoneUtils.normalize(recipient)
                if (map[key] !in verified) map[key] = status
            }
        }
        if (missingStatus != null) {
            for ((key, old) in map.toMap()) if (old == MsgStatus.SENDING) map[key] = missingStatus
        }
        return map.entries.joinToString(",") { "${it.key}=${it.value}" }
    }

    // ---- status updates from receivers ----

    /** Claim once before creating any provider rows or handing the send to Android. */
    internal suspend fun beginDispatch(messageId: Long, targets: List<String>, mms: Boolean): String? {
        outgoingRecovery.await()
        return db.withTransaction {
            val token = java.util.UUID.randomUUID().toString()
            if (targets.isEmpty() || db.messages().claimDispatch(messageId, token) == 0) {
                return@withTransaction null
            }
            for (target in targets.distinct()) {
                db.dispatches().put(OutgoingDispatch(messageId, target, token, mms,
                    DispatchPolicy.pending(1), DispatchPolicy.pending(1)))
            }
            token
        }
    }

    internal suspend fun registerDispatch(
        messageId: Long, target: String, token: String, partCount: Int,
        providerId: Long?, providerDate: Long? = null, stagedFile: String? = null
    ): Boolean = db.withTransaction {
        val row = db.dispatches().find(messageId, target, token) ?: return@withTransaction false
        val m = db.messages().byId(messageId) ?: return@withTransaction false
        if (m.deletedAt != null || m.dispatchToken != token || m.status != MsgStatus.SENDING ||
            row.handoffState != DispatchPolicy.PREPARED
        ) return@withTransaction false
        db.dispatches().put(row.copy(
            sent = DispatchPolicy.pending(partCount), delivered = DispatchPolicy.pending(partCount),
            providerId = providerId, providerDate = providerDate, stagedFile = stagedFile
        ))
        if (providerId != null && m.telephonyId == null) {
            db.messages().setTelephonyId(messageId, providerId, row.isMms)
        }
        true
    }

    internal suspend fun lookupDispatch(messageId: Long, target: String, token: String): OutgoingDispatch? =
        db.dispatches().find(messageId, target, token)

    /** One transactional reducer for radio/carrier callbacks: part/attempt identity
     * cannot be confused with another send, and fan-out results cannot overwrite each other. */
    internal suspend fun onDispatchResult(
        messageId: Long, target: String, token: String, part: Int, ok: Boolean,
        delivery: Boolean = false, dispatchFailed: Boolean = false, submissionUnknown: Boolean = false
    ) {
        val result = db.withTransaction {
            val m = db.messages().byId(messageId) ?: return@withTransaction null
            if (m.deletedAt != null || m.status == MsgStatus.CANCELED) return@withTransaction null
            val row = db.dispatches().find(messageId, target, token) ?: return@withTransaction null
            val updated = when {
                submissionUnknown && row.handoffState != DispatchPolicy.PREPARED ->
                    row.copy(handoffState = DispatchPolicy.CONFIRMATION_UNKNOWN)
                submissionUnknown || dispatchFailed -> row.copy(sent = row.sent.map { ch ->
                    DispatchPolicy.part(ch.toString(), 0, false).first()
                }.joinToString(""))
                delivery -> row.copy(delivered = DispatchPolicy.deliveryPart(row.delivered, part, ok))
                else -> row.copy(sent = DispatchPolicy.part(row.sent, part, ok))
            }
            if (updated == row) return@withTransaction null
            db.dispatches().put(updated)
            val rows = db.dispatches().forMessage(messageId)
            val states = rows.associate { it.target to dispatchStatus(it) }
            if (m.recipientStatuses.isNotBlank()) {
                db.messages().setRecipientStatuses(messageId, withDispatchStatuses(m, states))
            }
            val status = DispatchPolicy.aggregate(states.values)
            if (m.status != MsgStatus.READ_BY_RECIPIENT &&
                (m.status != MsgStatus.DELIVERED || status == MsgStatus.READ_BY_RECIPIENT)) {
                db.messages().setStatus(messageId, status)
            }
            m.convoId to updated
        } ?: return

        val row = result.second
        if (!row.isMms && row.providerId != null && row.providerDate != null) {
            val next = dispatchStatus(row)
            if (next != MsgStatus.SENDING && next != MsgStatus.SEND_UNCONFIRMED) {
                val box = if (next == MsgStatus.FAILED) Telephony.Sms.MESSAGE_TYPE_FAILED
                    else Telephony.Sms.MESSAGE_TYPE_SENT
                runCatching {
                    context.contentResolver.update(
                        android.content.ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, row.providerId),
                        ContentValues(1).apply { put(Telephony.Sms.TYPE, box) },
                        "${Telephony.Sms.DATE} = ?", arrayOf(row.providerDate.toString())
                    )
                }
            }
        }
        refreshAndPing(result.first)
    }

    /** Box moved in the system store (outbox -> sent/failed): reflect it on a
     *  linked outgoing row. Upgrade-only rules. */
    private suspend fun applyBoxHeal(existing: MessageEntity, boxNow: Int) {
        // A broadcast's first provider copy does not say whether every recipient
        // sent, and legacy native-store healing should not overwrite a new attempt.
        if (existing.dispatchToken.isNotEmpty() && existing.dispatchToken != "legacy") return
        val mapped = when (boxNow) {
            Telephony.Mms.MESSAGE_BOX_SENT -> MsgStatus.SENT
            5 -> MsgStatus.FAILED
            else -> null
        }
        if (mapped == MsgStatus.SENT && existing.status in
            listOf(MsgStatus.SENDING, MsgStatus.FAILED)
        ) {
            setStatusRespectingCancel(existing.id, MsgStatus.SENT)
            refreshConversation(existing.convoId); ChangeBus.ping()
        } else if (mapped == MsgStatus.FAILED && existing.status == MsgStatus.SENDING) {
            setStatusRespectingCancel(existing.id, MsgStatus.FAILED)
            refreshConversation(existing.convoId); ChangeBus.ping()
        }
    }

    /** MMS delivery-ind: look up the original sent message by MMS Message-ID
     *  and mark it delivered. */
    /** Answer read-report requests: for incoming MMS in this conversation
     *  whose sender asked for a read report (rr=128 on the telephony row),
     *  send an M-Read-Rec.ind now that the user has read them. The provider
     *  row's rr is set to 129 afterwards so each is answered exactly once. */
    /** One-shot: learn dimensions for parts from before the dims schema, so
     *  nothing is left to settle-and-shift on screen. Runs on IO at startup. */
    fun backfillPartDims() {
        scope.launch {
            try {
                // Bound memory and yield between batches; never fetch every legacy part
                // at startup. Bad files advance the cursor too, so no infinite retries.
                var after = 0L
                while (true) {
                    val page = db.parts().needingDimsPage(after)
                    if (page.isEmpty()) break
                    for (part in page) {
                        val d = imageDims(part.mimeType, part.filePath)
                        if (d.first > 0) db.parts().setDims(part.id, d.first, d.second)
                        after = part.id
                    }
                    kotlinx.coroutines.yield()
                }
            } catch (_: Exception) {}
        }
    }

    /** Intrinsic pixel size of an image file via bounds-only decode (cheap,
     *  no bitmap allocated). (0,0) for non-images or unreadable files. */
    fun imageDims(mime: String, path: String): Pair<Int, Int> {
        if (!mime.startsWith("image/")) return 0 to 0
        return try {
            val o = android.graphics.BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            android.graphics.BitmapFactory.decodeFile(path, o)
            if (o.outWidth > 0 && o.outHeight > 0) o.outWidth to o.outHeight else 0 to 0
        } catch (_: Exception) { 0 to 0 }
    }

    suspend fun sendPendingReadRecs(convoId: Long) = withContext(Dispatchers.IO) {
        // ContentResolver.query is a plain blocking binder call — unlike Room
        // suspend functions it does NOT hop threads by itself. Called from a
        // Main-dispatched coroutine it froze the UI for the whole per-message
        // scan (watchdog-proven: 4.7s / 18.9s / 7.8s). Everything below runs
        // on IO, whoever calls it.
        if (!Prefs.get(context).respondReadReports) {
            com.shomer.messages.util.DiagLog.log(
                context, "mms-delivery", "read-rec responder OFF by pref"
            )
            return@withContext
        }
        try {
            val since = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
            // perf: only the recent received MMS rows, filtered in SQL (was:
            // every message of the chat loaded, then filtered here)
            val msgs = db.messages().incomingMmsSince(convoId, since)
            for (m in msgs) {
                val tid = m.telephonyId ?: continue
                var mid: String? = null
                var rr = -1
                context.contentResolver.query(
                    Uri.parse("content://mms"), arrayOf("m_id", "rr"),
                    "_id = ?", arrayOf(tid.toString()), null
                )?.use { c ->
                    if (c.moveToFirst()) {
                        mid = c.getString(0)
                        rr = try { c.getInt(1) } catch (_: Exception) { -1 }
                    }
                }
                if (rr != 128 || mid.isNullOrBlank()) {
                    // once per tid per process — the finite ring buffer was
                    // filling with dozens of copies of this line (08-09 log)
                    if (rr != -1 && readRecScanLogged.add(tid)) {
                        com.shomer.messages.util.DiagLog.log(
                            context, "mms-delivery",
                            "read-rec scan: tid=$tid rr=$rr mid=${mid ?: "<none>"} — no response due"
                        )
                    }
                    continue
                }
                try {
                    val from = com.google.android.mms.pdu_alt.EncodedStringValue("insert-address-token")
                    val ind = com.google.android.mms.pdu_alt.ReadRecInd(
                        from, mid!!.toByteArray(), 18, /* MMS 1.2 */
                        com.google.android.mms.pdu_alt.PduHeaders.READ_STATUS_READ,
                        arrayOf(com.google.android.mms.pdu_alt.EncodedStringValue(m.address))
                    )
                    val bytes = com.google.android.mms.pdu_alt.PduComposer(context, ind).make()
                        ?: continue
                    val f = File(context.cacheDir, "read_rec_${System.currentTimeMillis()}")
                    f.writeBytes(bytes)
                    val uri = Uri.Builder()
                        .authority(context.packageName + ".MmsFileProvider")
                        .path(f.name).scheme(android.content.ContentResolver.SCHEME_CONTENT)
                        .build()
                    android.telephony.SmsManager.getDefault()
                        .sendMultimediaMessage(context, uri, null, null, null)
                    val cv = android.content.ContentValues(1).apply { put("rr", 129) }
                    context.contentResolver.update(
                        Uri.parse("content://mms/$tid"), cv, null, null
                    )
                    com.shomer.messages.util.DiagLog.log(
                        context, "mms-delivery", "read-rec sent for m_id=$mid to ${m.address}"
                    )
                } catch (e: Exception) {
                    com.shomer.messages.util.DiagLog.log(
                        context, "mms-delivery", "read-rec failed: ${e.message}"
                    )
                }
            }
        } catch (_: Exception) {}
    }

    private suspend fun redeemableMmsPart(part: PartEntity): Pair<File, Uri>? {
        val parent = db.messages().byId(part.messageId) ?: return null
        val mms = parent.telephonyId?.takeIf { it > 0 } ?: return null
        if (parent.isMine || !parent.isMms || !parent.telephonyIsMms || parent.deletedAt != null) return null
        val file = File(part.filePath)
        val partId = IncomingMmsCache.providerPartId(file.name, parent.id) ?: return null
        val root = File(context.filesDir, "parts").canonicalFile
        if (file.absoluteFile.parentFile?.canonicalFile != root ||
            file.canonicalFile != File(root, file.name)
        ) return null
        val provider = context.contentResolver
        val exact = android.content.ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, mms)
        val inbox = provider.query(exact, arrayOf(Telephony.Mms.MESSAGE_BOX, Telephony.Mms.MESSAGE_TYPE),
            null, null, null)?.use {
            it.moveToFirst() && it.getInt(0) == Telephony.Mms.MESSAGE_BOX_INBOX &&
                it.getInt(1) == com.google.android.mms.pdu_alt.PduHeaders.MESSAGE_TYPE_RETRIEVE_CONF
        } == true
        if (!inbox) return null
        val source = Uri.parse("content://mms/part/$partId")
        val belongs = provider.query(source, arrayOf("mid"), null, null, null)
            ?.use { it.moveToFirst() && it.getLong(0) == mms } == true
        return if (belongs) file to source else null
    }

    /** Only evict exact copies which can be rebuilt from the device's MMS store.
     * Leave composition, outgoing, saved, imported and working files alone. */
    suspend fun clearMmsCache() = withContext(Dispatchers.IO) {
        var after = 0L
        while (true) {
            val batch = db.parts().incomingCachePage(after)
            if (batch.isEmpty()) break
            for (part in batch) {
                after = part.id
                mmsIngestMutex.withLock {
                    try {
                        val (file, source) = redeemableMmsPart(part) ?: return@withLock
                        if (!file.isFile || file.length() != part.size ||
                            part.size !in 1..IncomingMmsCache.MAX_BYTES ||
                            db.parts().countByPath(part.filePath) != 1
                        ) return@withLock
                        val identical = context.contentResolver.openInputStream(source)?.use { native ->
                            file.inputStream().use { local ->
                                IncomingMmsCache.sameBytes(local, native, part.size)
                            }
                        } == true
                        if (identical) file.delete()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Unreadable provider or ambiguous ownership: keep the file.
                    }
                }
            }
        }
        ChangeBus.ping()
    }

    /** Recreate a missing cache file on demand, from the same local provider
     * row and part, without placing a network request or changing its DB key. */
    suspend fun restoreIncomingMmsCopies(parts: List<PartEntity>): Boolean = withContext(Dispatchers.IO) {
        var restored = false
        for (part in parts) {
            if (part.size !in 1..IncomingMmsCache.MAX_BYTES ||
                IncomingMmsCache.providerPartId(File(part.filePath).name, part.messageId) == null ||
                File(part.filePath).exists()
            ) continue
            mmsIngestMutex.withLock {
                var pending: File? = null
                try {
                    val (file, source) = redeemableMmsPart(part) ?: return@withLock
                    if (file.exists() || db.parts().countByPath(part.filePath) != 1) return@withLock
                    val temp = File.createTempFile(".mms-copy-", ".pending", file.parentFile)
                    pending = temp
                    val copied = context.contentResolver.openInputStream(source)?.use { input ->
                        temp.outputStream().use { output ->
                            IncomingMmsCache.copyExact(input, output, part.size)
                        }
                    } == true
                    if (copied && !file.exists() && temp.renameTo(file)) restored = true
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The provider no longer has a complete copy.
                } finally {
                    pending?.delete()
                }
            }
        }
        restored
    }

    suspend fun enforceAutoDelete(keep: Int) = withContext(Dispatchers.IO) {
        if (keep < 1) return@withContext
        for (c in db.conversations().visible()) {
            if (NotesChat.isNotes(c)) continue
            if (trimCompletedHistory(c.id, keep)) refreshConversation(c.id, allowTrim = false)
        }
        ChangeBus.ping()
    }

    /** Auto-download off: ingest a freshly persisted notification-ind as the
     *  tappable download stub, and notify like any incoming message. */
    suspend fun ingestNotificationStub(mmsId: Long) = withContext(Dispatchers.IO) {
        var dateMs = System.currentTimeMillis()
        try {
            context.contentResolver.query(
                Uri.parse("content://mms"), arrayOf("date"),
                "_id = ?", arrayOf(mmsId.toString()), null
            )?.use { c -> if (c.moveToFirst()) dateMs = c.getLong(0) * 1000L }
        } catch (_: Exception) {}
        val result = ingestMms(mmsId, dateMs, Telephony.Mms.MESSAGE_BOX_INBOX) ?: return@withContext
        val (msg, convo) = result
        if (!msg.isMine && !msg.blockedByKeyword) {
            com.shomer.messages.notify.NotificationHelper
                .notifyMessage(context, convo, msg)
        }
    }

    /** Public entry for MmsPushReceiver: apply a persisted read/delivery
     *  indication (matches the 0.9.50 behavior the engine gave us for free). */
    suspend fun applyMmsIndication(indId: Long, mType: Int) = handleMmsIndication(indId, mType)

    private suspend fun handleMmsIndication(indId: Long, mType: Int) = withContext(Dispatchers.IO) {
        try {
            var origMessageId: String? = null
            var st = -1
            // ONLY m_id and st here. These two columns exist on every provider.
            // 0.9.60 added read_status to this same projection — and on any ROM
            // whose provider lacks that column the whole query throws, which
            // took DELIVERY reports down along with read reports. read_status
            // is now read separately below so it can never do that again.
            var alreadyProcessed = false
            context.contentResolver.query(
                Uri.parse("content://mms"), arrayOf("m_id", "st", "read"),
                "_id = ?", arrayOf(indId.toString()), null
            )?.use { c ->
                if (c.moveToFirst()) {
                    origMessageId = c.getString(0)
                    st = try { c.getInt(1) } catch (_: Exception) { -1 }
                    alreadyProcessed = try { c.getInt(2) == 1 } catch (_: Exception) { false }
                }
            }
            // the sync path revisits every unlinked indication row on every
            // pass; a row we have applied is marked read=1 and skipped, which
            // stops the endless reprocessing (and the log flood) seen in the
            // field. Unmatched rows stay unmarked so a late-stored Message-ID
            // still gets its retry.
            if (alreadyProcessed) return@withContext
            // X-Mms-Read-Status, best-effort and fully isolated.
            var readStatus = -1
            if (mType == 136) {
                try {
                    context.contentResolver.query(
                        Uri.parse("content://mms"), arrayOf(Telephony.Mms.READ_STATUS),
                        "_id = ?", arrayOf(indId.toString()), null
                    )?.use { c -> if (c.moveToFirst()) readStatus = c.getInt(0) }
                } catch (_: Exception) { readStatus = -1 }
            }
            val kind = if (mType == 136) "read-orig-ind" else "delivery-ind"
            com.shomer.messages.util.DiagLog.log(
                context, "mms-delivery",
                "$kind: m_id=$origMessageId st=$st read_status=$readStatus"
            )
            val mid = origMessageId
            if (mid.isNullOrBlank()) {
                // no Message-ID on the notice: nothing to match it against
                com.shomer.messages.util.DiagLog.log(
                    context, "mms-delivery", "$kind has no m_id — dropped"
                )
                return@withContext
            }
            // find the SENT telephony row carrying that Message-ID. This only
            // works if the M-Send.conf gave us a Message-ID at send time and we
            // stored it (see MmsSentReceiverImpl) — the usual reason a report
            // "does nothing" is that this lookup misses, so it is logged.
            var sentTelephonyId: Long? = null
            context.contentResolver.query(
                Uri.parse("content://mms"), arrayOf(Telephony.Mms._ID),
                "m_id = ? AND ${Telephony.Mms.MESSAGE_BOX} = ${Telephony.Mms.MESSAGE_BOX_SENT}",
                arrayOf(mid), "date DESC"
            )?.use { c -> if (c.moveToFirst()) sentTelephonyId = c.getLong(0) }
            val tId = sentTelephonyId ?: run {
                if (unmatchedIndicationLogged.add(mid)) {
                    com.shomer.messages.util.DiagLog.log(
                        context, "mms-delivery",
                        "$kind: no SENT row carries m_id=$mid — dropped (was the " +
                            "Message-ID stored at send time?)"
                    )
                }
                return@withContext
            }
            // broadcast copies: only the first copy is linked directly, so
            // reports for the other copies resolve through the registry to the
            // ONE broadcast message — that's what feeds the per-recipient
            // "Delivered to N · Read by N" counts
            var viaBroadcast = false
            val m = db.messages().byTelephonyMms(tId)
                ?: com.shomer.messages.util.BroadcastCopies
                    .messageIdFor(context, tId)?.let { viaBroadcast = true; db.messages().byId(it) }
                ?: run {
                    com.shomer.messages.util.DiagLog.log(
                        context, "mms-delivery",
                        "$kind: telephony row $tId has no linked message — dropped"
                    )
                    return@withContext
                }
            val stamp = android.text.format.DateFormat.format(
                "MM-dd HH:mm", System.currentTimeMillis())

            // THE 0.9.50 RULE, verbatim, because it is the one that worked in
            // the field: a read-orig-ind arriving IS the read signal. No
            // conditions on read_status — that column's real-world contents on
            // these devices are unknown, and gating on an unknown is how read
            // reports silently died. Its value is captured in the log above so
            // the field can tell us what it actually holds; the DECISION does
            // not depend on it.
            val isRead = mType == 136
            // A read notice implies delivery a fortiori: nothing can be read
            // that was never delivered.
            val delivered = st == 129 || st == 134 || isRead
            val attempts = db.dispatches().forMessage(m.id)
            if (attempts.isNotEmpty() && attempts.none { it.isMms && it.providerId == tId }) {
                // This old provider copy is no longer the active attempt for
                // that recipient. A late report must not change a retry.
                return@withContext
            }

            appendDeliveryDebugCapped(
                m.id,
                if (mType == 136)
                    "[$stamp] MMS read report (read_status=$readStatus) -> read\n"
                else
                    "[$stamp] MMS delivery report st=$st -> " +
                        "${if (delivered) "delivered" else "not delivered"}\n"
            )
            val groupResult = viaBroadcast || m.address.contains("|") ||
                m.address.contains(",") || m.address.contains(";")
            if (!groupResult && delivered) db.withTransaction {
                val current = db.messages().byId(m.id) ?: return@withTransaction
                if (current.deletedAt == null &&
                    current.status in listOf(MsgStatus.SENDING, MsgStatus.SENT, MsgStatus.DELIVERED)) {
                    db.messages().setStatus(m.id,
                        if (isRead) MsgStatus.READ_BY_RECIPIENT else MsgStatus.DELIVERED)
                }
            }
            // group message: record WHICH recipient this notice is about, from
            // the indication's TO address row, so the meta line can say
            // "Delivered to X \u00b7 Read by Y"
            try {
                // group addresses are PIPE-joined ("a|b|c") — the old comma/
                // semicolon test never matched them, which is why group-MMS
                // messages showed a single status while broadcast showed
                // per-recipient counts (user-reported)
                if (groupResult) {
                    // WHO the notice is about depends on the PDU type
                    // (OMA-MMS-ENC): a DELIVERY-ind's To (151) is the
                    // recipient it reports on, but a READ-ORIG-ind's To is
                    // the ORIGINAL SENDER — us. The reader is its From (137).
                    // Reading 151 for both keyed every read mark to our own
                    // number: displayed as the wrong number before 0.9.99,
                    // and silently filtered out after it ("sometimes doesn't
                    // show read"). Same path serves group AND broadcast MMS.
                    var to151: String? = null
                    var from137: String? = null
                    context.contentResolver.query(
                        Uri.parse("content://mms/$indId/addr"),
                        arrayOf("address", "type"), null, null, null
                    )?.use { c ->
                        while (c.moveToNext()) {
                            val a = c.getString(0)
                            if (a.isNullOrBlank() || a == "insert-address-token") continue
                            when (c.getInt(1)) {
                                151 -> if (to151 == null) to151 = a
                                137 -> if (from137 == null) from137 = a
                            }
                        }
                    }
                    var who: String? = if (isRead) from137 ?: to151 else to151
                    // never key a mark to our own number — that's how the
                    // old bug hid reads; if a carrier puts us in both slots,
                    // fall back to the other one, else drop the mark
                    if (who != null && PhoneUtils.normalize(who!!) in ownNumbers) {
                        val alt = if (isRead) to151 else from137
                        who = if (alt != null && PhoneUtils.normalize(alt) !in ownNumbers) alt else null
                        if (who == null) {
                            com.shomer.messages.util.DiagLog.log(
                                context, "mms-delivery",
                                "report addr resolves to own number on all slots — mark dropped (ind=$indId)"
                            )
                        }
                    }
                    // X-Mms-Status gate: 129 Retrieved and 134 Forwarded mean
                    // the copy reached the recipient; 128 Expired, 130
                    // Rejected, 135 Unreachable must NOT mark Delivered
                    // (T-Mobile emits 134s in the field, 08-09 log)
                    if (!isRead && st !in intArrayOf(129, 134)) {
                        com.shomer.messages.util.DiagLog.log(
                            context, "mms-delivery",
                            "delivery-ind st=$st is not a delivered state — no per-recipient mark"
                        )
                    } else if (!who.isNullOrBlank()) {
                        val address = who
                        val key = PhoneUtils.normalize(address)
                        db.withTransaction {
                            val current = db.messages().byId(m.id) ?: return@withTransaction
                            if (current.deletedAt != null || current.status == MsgStatus.CANCELED) return@withTransaction
                            val active = db.dispatches().forMessage(current.id)
                            if (active.isNotEmpty() && active.none { it.isMms && it.providerId == tId }) {
                                return@withTransaction
                            }
                            val recipients = current.address.split("|", ",", ";")
                                .filter { it.isNotBlank() }
                            if (recipients.none { PhoneUtils.normalize(it) == key }) return@withTransaction
                            val map = current.recipientStatuses.split(",")
                                .filter { it.contains("=") }
                                .associate { it.substringBefore("=") to it.substringAfter("=") }
                                .toMutableMap()
                            val mark = if (isRead) "R" else "D"
                            if (map[key] != "R") map[key] = mark
                            db.messages().setRecipientStatuses(
                                current.id, map.entries.joinToString(",") { "${it.key}=${it.value}" }
                            )
                            val all = recipients.map { map[PhoneUtils.normalize(it)] }
                            when {
                                all.all { it == "R" || it == MsgStatus.READ_BY_RECIPIENT.toString() } ->
                                    db.messages().setStatus(current.id, MsgStatus.READ_BY_RECIPIENT)
                                current.status != MsgStatus.READ_BY_RECIPIENT && all.all {
                                    it in listOf("R", "D", MsgStatus.READ_BY_RECIPIENT.toString(), MsgStatus.DELIVERED.toString())
                                } -> db.messages().setStatus(current.id, MsgStatus.DELIVERED)
                                else -> Unit
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
            // applied: mark the indication row so no future pass re-runs it
            try {
                val cv = android.content.ContentValues(1).apply { put("read", 1) }
                context.contentResolver.update(
                    Uri.parse("content://mms/$indId"), cv, null, null
                )
            } catch (_: Exception) {}
            refreshAndPing(m.convoId)
        } catch (e: Exception) {
            com.shomer.messages.util.DiagLog.log(
                context, "mms-delivery", "indication handling failed: ${e.message}"
            )
        }
    }

    /** Reality wins: a sent confirmation flips CANCELED to SENT; a failure keeps CANCELED. */
    private suspend fun setStatusRespectingCancel(messageId: Long, newStatus: Int) {
        val m = db.messages().byId(messageId) ?: return
        if (m.status == MsgStatus.CANCELED && newStatus == MsgStatus.FAILED) return
        db.messages().setStatus(messageId, newStatus)
    }

    /** Append to a message's delivery trail, clamped to the newest 40 lines —
     *  it's append-only diagnostics and long-lived group threads grew it
     *  without bound. */
    private suspend fun appendDeliveryDebugCapped(id: Long, line: String) {
        db.messages().appendDeliveryDebug(id, line)
        val m = db.messages().byId(id) ?: return
        val lines = m.deliveryDebug.split("\n").filter { it.isNotBlank() }
        if (lines.size > 40) {
            db.messages().setDeliveryDebug(id, lines.takeLast(40).joinToString("\n") + "\n")
        }
    }

    fun parseStatuses(s: String): Map<String, Int> =
        s.split(",").mapNotNull {
            val idx = it.lastIndexOf('=')
            if (idx <= 0) null else it.substring(0, idx) to (it.substring(idx + 1).toIntOrNull() ?: 0)
        }.toMap()

    // ---- retry / resend / cancel ----

    suspend fun cancelSending(messageId: Long): Boolean {
        val m = db.messages().byId(messageId) ?: return false
        if (db.messages().cancelQueuedDispatch(messageId) == 0) return false
        refreshAndPing(m.convoId)
        return true
    }

    suspend fun armAutomaticRetry(messageId: Long): Boolean {
        val updated = db.withTransaction {
            val m = db.messages().byId(messageId) ?: return@withTransaction null
            if (!m.isMine || m.deletedAt != null || m.status != MsgStatus.FAILED) return@withTransaction null
            db.messages().setStatus(messageId, MsgStatus.RETRYING)
            m
        } ?: return false
        refreshAndPing(updated.convoId)
        return true
    }

    suspend fun retry(messageId: Long) = withContext(Dispatchers.IO) {
        outgoingRecovery.await()
        val queued = db.withTransaction {
            val m = db.messages().byId(messageId) ?: return@withTransaction null
            if (m.status !in listOf(MsgStatus.FAILED, MsgStatus.CANCELED, MsgStatus.RETRYING, MsgStatus.SEND_INTERRUPTED)) {
                return@withTransaction null
            }
            val convo = db.conversations().byId(m.convoId) ?: return@withTransaction null
            if (NotesChat.isNotes(convo)) return@withTransaction null
            // Existing wire recipients win over mutable group membership. For a
            // broadcast, resend only recipients with a known failed attempt.
            val original = m.address.split("|").filter { it.isNotBlank() }.ifEmpty { sendTargets(convo) }
            val attempts = db.dispatches().forMessage(m.id)
            val prior = parseStatuses(m.recipientStatuses)
            val broadcast = original.size > 1 && if (attempts.isEmpty()) {
                (m.dispatchMode.takeIf { it >= 0 } ?: convo.groupMode) == GroupMode.BROADCAST
            } else attempts.all { it.target.isNotEmpty() }
            val unsuccessful = if (broadcast && attempts.isNotEmpty()) {
                val failed = attempts.filter {
                    DispatchPolicy.dispatchStatus(it.sent, it.delivered) == MsgStatus.FAILED
                }.map { PhoneUtils.normalize(it.target) }.toSet()
                original.filter { itNormalized -> PhoneUtils.normalize(itNormalized) in failed }
            } else if (broadcast && m.status !in listOf(MsgStatus.CANCELED, MsgStatus.SEND_INTERRUPTED)) {
                // Legacy fan-out can contain a truncated key. Accept it only
                // when it singles out one of the original exact addresses.
                val legacyKeys = original.groupBy(DispatchPolicy::legacyPhoneKey)
                original.filter { address ->
                    val canonical = prior[PhoneUtils.normalize(address)]
                    val legacy = DispatchPolicy.legacyPhoneKey(address)
                    (canonical ?: prior[legacy]?.takeIf { legacyKeys[legacy]?.size == 1 }) == MsgStatus.FAILED
                }
            } else original
            if (unsuccessful.isEmpty() ||
                db.messages().claimRetry(m.id, m.status, System.currentTimeMillis()) == 0
            ) return@withTransaction null
            // A retry retains the old exact row as a known provider copy and
            // links the new provider outbox separately. No text/time purges.
            if (m.telephonyIsMms) m.telephonyId?.let {
                com.shomer.messages.util.BroadcastCopies.record(context, it, m.id)
            }
            db.messages().clearTelephonyId(m.id)
            Triple(m, unsuccessful, db.parts().byMessage(m.id))
        } ?: return@withContext
        val (m, targets, parts) = queued
        if (m.isMms || parts.isNotEmpty()) {
            Sender.sendMms(context, m.id, m.body, targets,
                parts.map { Triple(it.filePath, it.mimeType, it.fileName) })
        } else {
            Sender.sendSmsToAll(context, m.id, m.body, targets)
        }
        refreshAndPing(m.convoId)
    }

    // ---- scheduled ----

    /** store a note in the notes chat (local only, already read). */
    suspend fun saveNote(
        convoId: Long, text: String, attachments: List<Triple<String, String, String>> = emptyList()
    ): Long? = withContext(Dispatchers.IO) {
        val id = NotesChat.save(context, db, convoId, text, attachments) ?: return@withContext null
        if (text.isNotBlank()) extractElements(id, text)
        refreshConversation(convoId)
        ChangeBus.ping()
        id
    }

    suspend fun scheduleMessage(convoId: Long, text: String, sendAt: Long): Long? {
        val convo = db.conversations().byId(convoId) ?: return null
        if (NotesChat.isNotes(convo)) return saveNote(convoId, text)
        val addresses = sendTargets(convo)
        if (addresses.isEmpty() || text.isBlank()) return null
        val msg = MessageEntity(
            convoId = convoId, address = addresses.joinToString("|"), body = text, date = sendAt,
            isMine = true, status = MsgStatus.SCHEDULED, scheduledAt = sendAt,
            isMms = textUsesMms(text, addresses, convo), dispatchMode = convo.groupMode
        )
        val id = db.messages().insert(msg)
        setAlarm(id, sendAt)
        refreshAndPing(convoId)
        return id
    }

    suspend fun cancelScheduled(messageId: Long) {
        val m = db.withTransaction {
            val row = db.messages().byId(messageId) ?: return@withTransaction null
            if (db.messages().deleteScheduled(messageId) == 0) return@withTransaction null
            db.elements().deleteByMessage(messageId)
            row
        } ?: return
        cancelAlarm(messageId)
        refreshAndPing(m.convoId)
    }

    suspend fun fireScheduled(messageId: Long) = claimScheduledSend(messageId, sendNow = false)

    suspend fun sendScheduledNow(messageId: Long) {
        // Once chosen, closing the thread must not cancel between the durable
        // claim and dispatch. The real alarm and the UI still compete in SQL.
        scope.async { claimScheduledSend(messageId, sendNow = true) }.await()
    }

    private suspend fun claimScheduledSend(messageId: Long, sendNow: Boolean) {
        outgoingRecovery.await()
        val now = System.currentTimeMillis()
        val scheduled = db.withTransaction {
            val m = db.messages().byId(messageId) ?: return@withTransaction null
            if (m.status != MsgStatus.SCHEDULED || m.scheduledAt == null || (!sendNow && m.scheduledAt > now)) {
                return@withTransaction null
            }
            val convo = db.conversations().byId(m.convoId) ?: return@withTransaction null
            if (NotesChat.isNotes(convo)) return@withTransaction null
            val addresses = m.address.split("|").filter { it.isNotBlank() }
            if (addresses.isEmpty()) return@withTransaction null
            val mode = m.dispatchMode.takeIf { it >= 0 } ?: convo.groupMode
            val asMms = m.isMms || textUsesMms(m.body, addresses, convo.copy(groupMode = mode))
            if (db.messages().claimScheduled(messageId, now, addresses.joinToString("|"), asMms, sendNow) == 0) {
                return@withTransaction null
            }
            if (convo.isGroup) {
                db.messages().setRecipientStatuses(messageId,
                    addresses.joinToString(",") { "${PhoneUtils.normalize(it)}=${MsgStatus.SENDING}" })
            }
            Triple(m, addresses, asMms)
        } ?: return
        val (m, addresses, asMms) = scheduled
        cancelAlarm(messageId)
        if (asMms) Sender.sendMms(context, messageId, m.body, addresses, emptyList())
        else Sender.sendSmsToAll(context, messageId, m.body, addresses)
        extractElements(messageId, m.body)
        refreshAndPing(m.convoId)
    }

    fun rescheduleAllAlarms() {
        scope.launch {
            val now = System.currentTimeMillis()
            db.messages().scheduled().forEach { m ->
                val at = m.scheduledAt ?: return@forEach
                if (at <= now) fireScheduled(m.id) else setAlarm(m.id, at)
            }
        }
    }

    private fun setAlarm(messageId: Long, at: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = scheduledPi(messageId)
        try {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                am.setWindow(AlarmManager.RTC_WAKEUP, at, 60_000L, pi)
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            }
        } catch (_: SecurityException) {
            am.set(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    private fun cancelAlarm(messageId: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(scheduledPi(messageId))
    }

    private fun scheduledPi(messageId: Long): PendingIntent {
        val i = Intent(context, ScheduledSendReceiver::class.java).putExtra("message_id", messageId).apply {
            data = Uri.parse("dsms-callback://schedule/$messageId")
        }
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 23) flags = flags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, 0, i, flags)
    }

    // ============================== Recycle bin ==============================

    /** Remove a message's backing row from the OS telephony provider. Without
     *  this a soft-deleted message is re-imported the next time the content
     *  observer fires or the user runs re-sync / reimport — the "deleted
     *  messages came back" bug. Locked messages are exempt (a lock means keep). */
    private fun deleteFromTelephony(m: MessageEntity) {
        val tId = m.telephonyId ?: return
        try {
            val uri = if (m.telephonyIsMms)
                android.net.Uri.parse("content://mms/$tId")
            else android.net.Uri.parse("content://sms/$tId")
            context.contentResolver.delete(uri, null, null)
        } catch (_: Exception) {}
    }

    suspend fun deleteMessage(messageId: Long) {
        val m = db.messages().byId(messageId) ?: return
        db.messages().softDelete(messageId, System.currentTimeMillis())
        if (!m.locked) deleteFromTelephony(m)
        refreshAndPing(m.convoId)
    }

    /** Wipe messages/conversations and re-import from the phone's message store.
     *  Fixes conversations that were mis-grouped by the old import. Keeps keywords
     *  and settings; app-only flags on messages (locks, schedules) are lost. */
    suspend fun reimportAll(onProgress: (Int) -> Unit) {
        // notes live only in the app: carry them across the wipe
        val notes = NotesChat.snapshot(db)
        db.elements().deleteAll()
        db.parts().deleteAll()
        db.messages().deleteAll()
        db.conversations().deleteAll()
        try {
            // files only: notes' attachments live in parts/notes/ and stay
            File(context.filesDir, "parts").listFiles()?.forEach { if (it.isFile) runCatching { it.delete() } }
        } catch (_: Exception) {}
        importFromTelephony(onProgress)
        if (notes != null) {
            NotesChat.putBack(context, db, notes.first, notes.second)
            db.conversations().byKey(NotesChat.KEY)?.let { refreshConversation(it.id) }
        }
        ChangeBus.ping()
    }

    /** Mute a conversation. Muting and blocking are mutually exclusive — set
     *  one and the other clears, so the menu never shows a stale "unmute" next
     *  to an active block. */
    suspend fun setMuted(convoId: Long, muted: Boolean) {
        db.conversations().setMuted(convoId, muted)
        if (muted) db.conversations().setNotifBlocked(convoId, false)
        com.shomer.messages.notify.NotificationHelper
            .refreshConvoChannels(context, convoId)
        ChangeBus.ping()
    }

    suspend fun setNotifBlocked(convoId: Long, blocked: Boolean) {
        db.conversations().setNotifBlocked(convoId, blocked)
        if (blocked) db.conversations().setMuted(convoId, false)
        com.shomer.messages.notify.NotificationHelper
            .refreshConvoChannels(context, convoId)
        ChangeBus.ping()
    }

    /** Per-conversation notification tone ("" = follow app default, "silent" = no sound). */
    suspend fun setConversationTone(convoId: Long, tone: String) {
        db.conversations().setCustomTone(convoId, tone)
        com.shomer.messages.notify.NotificationHelper.refreshConvoChannels(context, convoId)
        ChangeBus.ping()
    }

    /** Per-conversation vibration: 0 follow app, 1 on, 2 off. */
    suspend fun setConversationVibrate(convoId: Long, mode: Int) {
        db.conversations().setVibrateMode(convoId, mode)
        com.shomer.messages.notify.NotificationHelper.refreshConvoChannels(context, convoId)
        ChangeBus.ping()
    }

    suspend fun deleteMessages(ids: Collection<Long>, includeLocked: Boolean) {
        var convoId = -1L
        val now = System.currentTimeMillis()
        for (id in ids) {
            val m = db.messages().byId(id) ?: continue
            if (m.locked && !includeLocked) continue
            db.messages().softDelete(id, now)
            deleteFromTelephony(m)
            convoId = m.convoId
        }
        if (convoId > 0) refreshAndPing(convoId)
    }

    suspend fun deleteThread(convoId: Long, includeLocked: Boolean) {
        // capture backing rows BEFORE the soft delete so we can purge telephony
        val victims = db.messages().threadMessagesForDelete(convoId, if (includeLocked) 1 else 0)
        db.messages().softDeleteThread(convoId, System.currentTimeMillis(), if (includeLocked) 1 else 0)
        for (m in victims) deleteFromTelephony(m)
        db.conversations().setDraft(convoId, "")
        refreshAndPing(convoId)
    }

    suspend fun restoreMessage(messageId: Long) {
        val m = db.messages().byId(messageId) ?: return
        db.messages().restore(messageId)
        refreshAndPing(m.convoId)
    }

    suspend fun hardDeleteMessage(messageId: Long) {
        val m = db.messages().byId(messageId)
        db.parts().byMessage(messageId).forEach { runCatching { File(it.filePath).delete() } }
        db.parts().deleteByMessage(messageId)
        db.elements().deleteByMessage(messageId)
        db.messages().hardDelete(messageId)
        m?.let { refreshAndPing(it.convoId) }
    }

    /** Auto-empty: does NOT respect locks (lock is already cleared when a message enters the bin). */
    fun cleanRecycleBin() {
        scope.launch {
            val days = Prefs.get(context).binRetentionDays
            if (days <= 0) return@launch
            val cutoff = System.currentTimeMillis() - days * 86_400_000L
            db.messages().expiredBinIds(cutoff).forEach { hardDeleteMessage(it) }
        }
    }

    // ============================== Contact name cache ==============================

    private val contactsRefreshMutex = kotlinx.coroutines.sync.Mutex()
    fun refreshContactNames(force: Boolean = false) {
        scope.launch {
          contactsRefreshMutex.withLock {
            val prefs = Prefs.get(context)
            val now = System.currentTimeMillis()
            if (!force && now - prefs.contactsRefreshedAt < 60_000L) return@launch
            if (!ContactsHelper.hasPermission(context)) return@launch
            val contacts = ContactsHelper.loadAllOrNull(context) ?: return@launch
            prefs.contactsRefreshedAt = now
            val nameByKey = HashMap<String, String>()
            val photoByKey = HashMap<String, String>()
            contacts.forEach {
                val k = PhoneUtils.normalize(it.number)
                nameByKey[k] = it.name
                if (it.photoUri.isNotBlank()) photoByKey[k] = it.photoUri
            }
            var changed = false
            db.conversations().all().forEach { convo ->
                if (NotesChat.isNotes(convo)) return@forEach
                val names = convo.addressList().map { nameByKey[PhoneUtils.normalize(it)] ?: "" }
                val joined = names.joinToString("|")
                val photo = if (!convo.isGroup)
                    photoByKey[PhoneUtils.normalize(convo.addressList().firstOrNull() ?: "")] ?: ""
                else ""
                if (joined != convo.cachedNames || photo != convo.cachedPhotoUri) {
                    db.conversations().setCachedNames(convo.id, joined, photo)
                    changed = true
                }
            }
            // A photo's bytes can change without URI/name metadata changing.
            // Drop finished badge bitmaps so the next bind fetches current bytes.
            if (force) com.shomer.messages.ui.ContactPhotoMemory.clear()
            if (changed || force) ChangeBus.ping()
          }
        }
    }

    // ============================== Initial import & reconciliation ==============================

    /** One-time import of the system SMS/MMS store into our DB. Reports progress 0..100. */
    @SuppressLint("Range")
    /** [onSteps]: real counts per phase — 0 = checking own number (sent MMS),
     *  1 = messages, 2 = chat summaries — for a progress text "N of M". */
    suspend fun importFromTelephony(
        onProgress: (Int) -> Unit,
        onSteps: ((phase: Int, done: Int, total: Int) -> Unit)? = null
    ) = try {
        bulkImporting = true
        db.withTransaction { importFromTelephonyInner(onProgress, onSteps) }
    } finally {
        bulkImporting = false
        // names + photos for every chat, one contacts read (also covers the
        // chats made while bulkImporting skipped the per-chat lookups)
        refreshContactNames(force = true)
    }

    /** True while the full import runs (per-chat contact lookups wait). */
    @Volatile
    private var bulkImporting = false

    private suspend fun importFromTelephonyInner(
        onProgress: (Int) -> Unit,
        onSteps: ((phase: Int, done: Int, total: Int) -> Unit)?
    ) = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        // Import can run again any time (Settings > Import from phone). With
        // messages already here, an SMS is also skipped when the same chat
        // already holds the same text, same direction, within 5 seconds (a copy
        // the app stored itself under another phone _id or none).
        val dbWasEmpty = db.messages().count() == 0

        // learn this phone's own number(s) from sent MMS senders FIRST — without
        // this, sent and received group messages computed different conversation
        // keys and sent messages landed in a parallel copy of the group
        try {
            val sentIds = ArrayList<Long>()
            // restore speed: a vote over the newest 200 sent MMS is as good
            // as over all of them (one provider query each was the cost)
            resolver.query(
                Telephony.Mms.CONTENT_URI, arrayOf(Telephony.Mms._ID, Telephony.Mms.MESSAGE_BOX),
                "${Telephony.Mms.MESSAGE_BOX} != ${Telephony.Mms.MESSAGE_BOX_INBOX}", null,
                "${Telephony.Mms.DATE} DESC"
            )?.use { c -> while (c.moveToNext() && sentIds.size < 200) sentIds.add(c.getLong(0)) }
            // MAJORITY VOTE: the true own number appears as From on nearly
            // every sent row; a wrong address (foreign app's rows, a restore's
            // bad guess) appears on few. Only addresses on >=3 rows AND >=20%
            // of observations are trusted — one-off pollution can't get in.
            val tally = HashMap<String, Int>()
            var observations = 0
            var checked = 0
            for (id in sentIds) {
                checked++
                if (checked % 20 == 0) onSteps?.invoke(0, checked, sentIds.size)
                resolver.query(
                    Uri.parse("content://mms/$id/addr"), arrayOf("address", "type"),
                    "type = 137", null, null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val a = c.getString(0) ?: continue
                        if (a.isNotBlank() && a != "insert-address-token") {
                            val n = PhoneUtils.normalize(a)
                            if (n.isNotBlank()) { tally[n] = (tally[n] ?: 0) + 1; observations++ }
                        }
                    }
                }
            }
            val trusted = tally.filter { (_, n) -> n >= 3 && n * 5 >= observations }.keys
            if (trusted.isNotEmpty()) learnOwnNumbers(trusted)
            if (tally.size > trusted.size) {
                com.shomer.messages.util.DiagLog.log(
                    context, "mms-ingest",
                    "own-number vote: trusted=${trusted.joinToString()} " +
                        "rejected=${(tally.keys - trusted).joinToString()}"
                )
            }
        } catch (_: Exception) {}

        var smsTotal = 0
        resolver.query(Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms._ID), null, null, null)
            ?.use { smsTotal = it.count }
        var mmsTotal = 0
        resolver.query(Telephony.Mms.CONTENT_URI, arrayOf(Telephony.Mms._ID), null, null, null)
            ?.use { mmsTotal = it.count }
        val total = (smsTotal + mmsTotal).coerceAtLeast(1)
        var done = 0
        val convoCache = HashMap<String, ConversationEntity>()

        // SMS
        try {
            resolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(
                    Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY,
                    Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.READ
                ),
                null, null, "${Telephony.Sms.DATE} ASC"
            )?.use { c ->
                while (c.moveToNext()) {
                    done++
                    if (done % 50 == 0) { onProgress(done * 100 / total); onSteps?.invoke(1, done, total) }
                    val tId = c.getLong(0)
                    if (db.messages().existsByTelephonyId(tId, false)) continue
                    val address = c.getString(1) ?: continue
                    val body = c.getString(2) ?: ""
                    val date = c.getLong(3)
                    if (com.shomer.messages.util.BroadcastCopies
                            .isSmsCopy(context, tId, date)) continue
                    val type = c.getInt(4)
                    val read = c.getInt(5) == 1
                    val isMine = type != Telephony.Sms.MESSAGE_TYPE_INBOX
                    if (type == Telephony.Sms.MESSAGE_TYPE_DRAFT) continue
                    val status = when (type) {
                        Telephony.Sms.MESSAGE_TYPE_INBOX -> MsgStatus.RECEIVED
                        Telephony.Sms.MESSAGE_TYPE_FAILED -> MsgStatus.FAILED
                        Telephony.Sms.MESSAGE_TYPE_OUTBOX, Telephony.Sms.MESSAGE_TYPE_QUEUED -> MsgStatus.FAILED
                        else -> MsgStatus.SENT
                    }
                    // broadcast dummy rows in some apps use "|" joined addresses
                    val addresses = address.split("|").filter { it.isNotBlank() }.ifEmpty { listOf(address) }
                    // one lookup per address set, not one per message
                    val convo = convoCache.getOrPut(address) { getOrCreateConversation(addresses) }
                    if (!dbWasEmpty &&
                        db.messages().existsSimilar(convo.id, isMine, body, date - 5000, date + 5000)) continue
                    db.messages().insert(
                        MessageEntity(
                            convoId = convo.id, address = address, body = body, date = date,
                            isMine = isMine, status = status, read = read || isMine,
                            telephonyId = tId, telephonyIsMms = false
                        )
                    )
                }
            }
        } catch (_: Exception) {}

        // MMS
        try {
            resolver.query(
                Telephony.Mms.CONTENT_URI,
                arrayOf(Telephony.Mms._ID, Telephony.Mms.DATE, Telephony.Mms.MESSAGE_BOX),
                null, null, "${Telephony.Mms.DATE} ASC"
            )?.use { c ->
                while (c.moveToNext()) {
                    done++
                    if (done % 20 == 0) { onProgress(done * 100 / total); onSteps?.invoke(1, done, total) }
                    val id = c.getLong(0)
                    if (db.messages().existsByTelephonyId(id, true)) continue
                    ingestMms(id, c.getLong(1) * 1000L, c.getInt(2), bulk = true)
                }
            }
        } catch (_: Exception) {}

        // sent MMS ingested above default to unread=false handled in ingestMms; mark imported received as read
        onProgress(100)
        onSteps?.invoke(1, total, total)
        val all = db.conversations().all()
        // one recount per chat, once (counts, snippet, date)
        all.forEachIndexed { i, convo ->
            // imported history starts read; on a re-run, keep what is unread unread
            if (dbWasEmpty) db.messages().markThreadRead(convo.id)
            refreshConversation(convo.id)
            if (i % 5 == 0 || i == all.size - 1) onSteps?.invoke(2, i + 1, all.size)
        }
        refreshContactNames(force = true)
        ChangeBus.ping()
    }

    /** Safety net: pull anything another app wrote to telephony in the last 48h that we don't have.
     *  Matching rule: timestamp window + address (+ body). */
    @SuppressLint("Range")
    /** Set while restore bulk-writes into telephony, so the content observer
     *  doesn't ingest half-written rows into a database we're about to wipe. */
    @Volatile
    var syncSuspended = false

    fun syncRecentFromTelephony() {
        if (syncSuspended) return
        // one pass at a time: overlapping passes each
        // inserted the same new rows
        scope.launch { syncMutex.withLock { syncRecentPass() } }
    }

    private suspend fun syncRecentPass() {
        run {
            val resolver = context.contentResolver
            val cutoff = System.currentTimeMillis() - 48 * 3600_000L
            try {
                resolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(
                        Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY,
                        Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.READ
                    ),
                    "${Telephony.Sms.DATE} > ?", arrayOf(cutoff.toString()), null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val tId = c.getLong(0)
                        if (db.messages().existsByTelephonyId(tId, false)) continue
                        // wait for a receive in progress, then look again
                        smsInsertMutex.withLock { }
                        if (db.messages().existsByTelephonyId(tId, false)) continue
                        val address = c.getString(1) ?: continue
                        val body = c.getString(2) ?: ""
                        val date = c.getLong(3)
                        if (com.shomer.messages.util.BroadcastCopies
                                .isSmsCopy(context, tId, date)) continue
                        val type = c.getInt(4)
                        val isMine = type != Telephony.Sms.MESSAGE_TYPE_INBOX
                        // GROUP-SMS DUPLICATE RACE: Sender inserts the provider
                        // row FIRST and registers/links it a moment later — but
                        // this observer-driven pass can land in between, see an
                        // unowned outgoing row, and ingest it as a duplicate
                        // 1:1 message to that member. Fresh outgoing rows are
                        // mid-fan-out: leave them for the next pass, by which
                        // time they're linked or registered.
                        if (isMine && System.currentTimeMillis() - date < 15_000L) continue
                        val convo = getOrCreateConversation(listOf(address))
                        if (db.messages().existsSimilar(convo.id, isMine, body, date - 5000, date + 5000)) continue
                        if (type == Telephony.Sms.MESSAGE_TYPE_DRAFT) continue
                        val status = when (type) {
                            Telephony.Sms.MESSAGE_TYPE_INBOX -> MsgStatus.RECEIVED
                            Telephony.Sms.MESSAGE_TYPE_FAILED -> MsgStatus.FAILED
                            Telephony.Sms.MESSAGE_TYPE_OUTBOX, Telephony.Sms.MESSAGE_TYPE_QUEUED ->
                                if (System.currentTimeMillis() - date < 10 * 60 * 1000) MsgStatus.SENDING
                                else MsgStatus.FAILED
                            else -> MsgStatus.SENT
                        }
                        val id = db.messages().insert(
                            MessageEntity(
                                convoId = convo.id, address = address, body = body, date = date,
                                isMine = isMine, status = status, read = c.getInt(5) == 1 || isMine,
                                telephonyId = tId, telephonyIsMms = false
                            )
                        )
                        extractElements(id, body)
                        refreshConversation(convo.id)
                    }
                }
            } catch (_: Exception) {}
            try {
                resolver.query(
                    Telephony.Mms.CONTENT_URI,
                    arrayOf(Telephony.Mms._ID, Telephony.Mms.DATE, Telephony.Mms.MESSAGE_BOX),
                    "${Telephony.Mms.DATE} > ?", arrayOf((cutoff / 1000).toString()), null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        if (db.messages().existsByTelephonyId(id, true)) {
                            // known row: still reflect box movement (this is the
                            // path that used to skip, leaving twins frozen at
                            // "Sending" forever)
                            db.messages().byTelephonyMms(id)?.let { existing ->
                                if (existing.isMine) applyBoxHeal(existing, c.getInt(2))
                                // Provider notifications often precede addr/part writes.
                                mmsIngestMutex.withLock { healExistingMms(existing, id) }
                            }
                            continue
                        }
                        // BROADCAST-MMS FAN-OUT RACE (same as the SMS one): the
                        // engine inserts each copy's pdu row, and this pass can
                        // land before linkRow registers it — ingesting the copy
                        // as a duplicate 1:1 message ("MMS shows in the group
                        // AND individually", user report). Fresh outgoing rows
                        // are mid-fan-out: next pass sees them registered.
                        val boxNow = c.getInt(2)
                        if (boxNow != Telephony.Mms.MESSAGE_BOX_INBOX &&
                            System.currentTimeMillis() - c.getLong(1) * 1000 < 15_000L
                        ) continue
                        // a bare notification row (130) whose real message has
                        // already been downloaded and ingested under a different
                        // _id: skip it, or the "Tap to download" stub reappears
                        var trId130: String? = null
                        var mType130 = 0
                        try {
                            resolver.query(Uri.parse("content://mms"),
                                arrayOf("tr_id", "m_type"), "_id = ?",
                                arrayOf(id.toString()), null)?.use { mc ->
                                if (mc.moveToFirst()) {
                                    trId130 = mc.getString(0); mType130 = mc.getInt(1)
                                }
                            }
                        } catch (_: Exception) {}
                        if (mType130 == 130 && !trId130.isNullOrBlank()) {
                            var already = false
                            try {
                                resolver.query(Uri.parse("content://mms"), arrayOf("_id"),
                                    "m_type = 132 AND tr_id = ?", arrayOf(trId130), null)
                                    ?.use { dc -> already = dc.count > 0 }
                            } catch (_: Exception) {}
                            if (already) {
                                try { resolver.delete(Uri.parse("content://mms/$id"), null, null) }
                                catch (_: Exception) {}
                                continue
                            }
                        }
                        ingestMms(id, c.getLong(1) * 1000L, c.getInt(2))
                    }
                }
            } catch (_: Exception) {}
            ChangeBus.ping()
        }
    }

    // ============================== misc ==============================

    private suspend fun refreshAndPing(convoId: Long) {
        refreshConversation(convoId)
        ChangeBus.ping()
    }

    companion object {
        @Volatile private var instance: Repo? = null
        fun get(context: Context): Repo = instance ?: synchronized(this) {
            instance ?: Repo(context.applicationContext).also { instance = it }
        }
        fun smsManagerFor(context: Context, subId: Int): SmsManager {
            return try {
                if (subId >= 0) {
                    if (Build.VERSION.SDK_INT >= 31)
                        context.getSystemService(SmsManager::class.java).createForSubscriptionId(subId)
                    else @Suppress("DEPRECATION") SmsManager.getSmsManagerForSubscriptionId(subId)
                } else {
                    if (Build.VERSION.SDK_INT >= 31) context.getSystemService(SmsManager::class.java)
                    else @Suppress("DEPRECATION") SmsManager.getDefault()
                }
            } catch (_: Exception) {
                @Suppress("DEPRECATION") SmsManager.getDefault()
            }
        }
    }
}
