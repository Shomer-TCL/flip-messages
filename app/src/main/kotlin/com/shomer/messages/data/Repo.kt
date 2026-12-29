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
import com.shomer.messages.sms.AutoReplyAlarm
import com.shomer.messages.sms.MmsPushReceiver
import com.shomer.messages.sms.Sender
import com.shomer.messages.util.ContactsHelper
import com.shomer.messages.util.ElementExtractor
import com.shomer.messages.util.MessageReactions
import com.shomer.messages.util.PhoneUtils
import com.shomer.messages.util.AutoReply
import com.shomer.messages.util.ChatFilter
import com.shomer.messages.util.MessagingPolicy
import com.shomer.messages.util.Prefs
import com.shomer.messages.util.ReactionParser
import com.shomer.messages.util.ReactionSettings
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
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
    private val scheduled = java.util.concurrent.atomic.AtomicBoolean()
    fun ping() {
        if (!scheduled.compareAndSet(false, true)) return
        main.post {
            scheduled.set(false)
            listeners.forEach { it() }
        }
    }
}

class Repo private constructor(private val context: Context) {

    val db = AppDb.get(context)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
        if (!DatabaseRecovery.isOpenError(error)) {
            // Keep the pre-existing handling for unrelated programming errors.
            Thread.currentThread().uncaughtExceptionHandler?.uncaughtException(Thread.currentThread(), error)
        }
    })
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
    private val restoreInterlock = RestoreInterlock()
    private val syncMutex = restoreInterlock.sync
    private val recentSyncRequests = kotlinx.coroutines.channels.Channel<Unit>(
        kotlinx.coroutines.channels.Channel.CONFLATED,
    )
    private val recentSyncWorker by lazy {
        scope.launch {
            for (request in recentSyncRequests) {
                syncMutex.withLock {
                    if (!restoreInterlock.restoring) syncRecentPass()
                }
            }
        }
    }

    // transaction ids we've already fired a sync-path fallback download for, so
    // repeated observer passes don't kick off the same download over and over
    // m_ids whose "no SENT row" miss has been logged once already
    private val unmatchedIndicationLogged =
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

    private suspend fun routeProviderGroup(addresses: List<String>): ConversationEntity = convoMutex.withLock {
        val precise = PhoneUtils.convoKey(addresses)
        val wireKey = "wire-mms:$precise"
        db.conversations().byKey(wireKey)?.let { return@withLock it }
        findConversationForAddresses(addresses)?.takeIf { it.groupMode == GroupMode.GROUP_MMS }
            ?.let { return@withLock it }
        val convo = ConversationEntity(convoKey = wireKey, addresses = addresses.joinToString("|"),
            isGroup = true, groupMode = GroupMode.GROUP_MMS)
        db.conversations().byKey(wireKey) ?: insertConversation(convo)
    }

    suspend fun getOrCreateConversation(addresses: List<String>): ConversationEntity = withContext(Dispatchers.IO) { convoMutex.withLock {
        val clean = addresses.map { it.trim() }.filter { it.isNotBlank() }.distinctBy { PhoneUtils.normalize(it) }
        val key = PhoneUtils.convoKey(clean)
        findConversationForAddresses(clean)?.let { return@withLock it }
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
                return@withLock match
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
        val fresh = withFilter(c)
        val id = db.conversations().insert(fresh)
        if (id > 0) fresh.copy(id = id) else db.conversations().byKey(key)!!
    } }

    private suspend fun insertConversation(c: ConversationEntity): ConversationEntity {
        val fresh = withFilter(c)
        return fresh.copy(id = db.conversations().insert(fresh))
    }

    // ============================== Whitelist / blacklist of chats ==============================

    private val chatFilterMutex = Mutex()

    // SharedPreferences.all is one atomic snapshot, including the lists and
    // mode; never combine a changed mode with an older list mid-decision.
    private fun policy(): MessagingPolicy {
        val all = Prefs.get(context).sp.all
        fun entries(key: String) = (all[key] as? Set<*>)?.filterIsInstance<String>()?.toSet().orEmpty()
        return MessagingPolicy(
            (all["chat_filter_mode"] as? String)?.takeIf { it in ChatFilter.MODES } ?: ChatFilter.OFF,
            entries("chat_whitelist"), entries("chat_blacklist"),
            all["chat_filter_contacts"] == true, all["chat_filter_codes"] != false,
            PhoneUtils::normalize
        )
    }

    private fun isLiveContact(address: String): Boolean {
        if (!ContactsHelper.hasPermission(context) || address.isBlank() || '@' in address) return false
        val want = PhoneUtils.normalize(address)
        val uri = Uri.withAppendedPath(android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address))
        return runCatching {
            context.contentResolver.query(uri, arrayOf(android.provider.ContactsContract.PhoneLookup.NUMBER),
                null, null, null)?.use { rows ->
                var match = false
                while (rows.moveToNext()) if (PhoneUtils.normalize(rows.getString(0).orEmpty()) == want) {
                    match = true
                    break
                }
                match
            } ?: false
        }.getOrDefault(false)
    }

    /** Must be invoked with policy/Room admission serialized. */
    private suspend fun refreshFilterFlags(c: ConversationEntity, current: MessagingPolicy): ConversationEntity {
        val fresh = withFilter(c, current)
        if (fresh.filtered != c.filtered || fresh.walled != c.walled)
            db.conversations().setFiltered(c.id, fresh.filtered, fresh.walled)
        return fresh
    }

    /** A new chat is judged as it is made, so nothing of it can show in between. */
    private fun withFilter(c: ConversationEntity, current: MessagingPolicy = policy()): ConversationEntity {
        val out = !NotesChat.isNotes(c) && !current.allows(c.addressList(), isContact = ::isLiveContact)
        return c.copy(filtered = out, walled = ChatFilter.walls(current.mode, out))
    }

    /** SIM rows retain their original identity for operations, but display only
     * the independently allowed projection. */
    suspend fun visibleSimText(address: String, body: String): String? {
        val p = policy()
        val allowed = p.incoming(listOf(address), body, isNumberBlocked(address) || matchesKeyword(body, address), ::isLiveContact)
        return when (allowed.kind) {
            MessagingPolicy.Kind.NORMAL -> body
            MessagingPolicy.Kind.CODE_ONLY -> allowed.code
            MessagingPolicy.Kind.BLOCKED -> null
        }
    }

    /** All native settings changes use the same visibility->policy->Room lock
     * order as shade admission. Projection changes commit as one transaction;
     * queued sends newly denied by the policy are durably revoked. */
    suspend fun applyChatFilter() = updateChatFilter { }

    private suspend fun updateChatFilter(change: (Prefs) -> Unit): Unit = withContext(Dispatchers.IO) {
        val touched = LinkedHashSet<Long>()
        val canceledAlarms = LinkedHashSet<Long>()
        com.shomer.messages.notify.NotificationHelper.changeFiltered(context) {
            chatFilterMutex.withLock {
                change(Prefs.get(context))
                val current = policy()
                // Avoid per-chat provider lookups during a full projection.
                val contacts = if (current.allowContacts)
                    ContactsHelper.loadAllOrNull(context).orEmpty().mapTo(HashSet()) { PhoneUtils.normalize(it.number) }
                else emptySet()
                db.withTransaction {
                    touched += db.messages().chatsWithPasses()
                    db.messages().clearPasses()
                    for (c in db.conversations().all()) {
                        val out = !NotesChat.isNotes(c) && !current.allows(c.addressList(),
                            isContact = { PhoneUtils.normalize(it) in contacts })
                        val walled = ChatFilter.walls(current.mode, out)
                        if (out != c.filtered || walled != c.walled) {
                            db.conversations().setFiltered(c.id, out, walled)
                            touched += c.id
                        }
                        if (walled) touched += c.id // withdraw even legacy raw notification previews
                        if (walled && current.allowCodes) {
                            var after = 0L
                            while (true) {
                                val page = db.messages().projectionPage(c.id, after, 100)
                                if (page.isEmpty()) break
                                for (m in page) {
                                    after = m.id
                                    if (m.isMine || m.blockedByKeyword || m.deletedAt != null ||
                                        m.mmsIncomplete || MmsStub.isStub(m.body)) continue
                                    val code = com.shomer.messages.util.VerificationCodes.extract(m.body)?.token.orEmpty()
                                    if (code.isNotBlank()) {
                                        db.messages().setFilterProjection(m.id, code)
                                        touched += c.id
                                    }
                                }
                            }
                        }
                    }
                    var after = 0L
                    while (true) {
                        val pending = db.messages().policyPendingPage(after, 100)
                        if (pending.isEmpty()) break
                        for (m in pending) {
                            after = m.id
                            val c = db.conversations().byId(m.convoId) ?: continue
                            if (NotesChat.isNotes(c)) continue
                            // Blocked automatic replies are never revived by
                            // a policy change; final exact permit revalidates.
                            if (!m.blockedAutoReply && outgoingAllowed(c, m.address.split("|"), m.subId, current)) continue
                            db.messages().markPolicyRevoked(m.id)
                            when (m.status) {
                                MsgStatus.SCHEDULED -> if (db.messages().interruptDueSchedule(m.id, Long.MAX_VALUE) == 1)
                                    canceledAlarms += m.id
                                MsgStatus.RETRYING -> db.messages().cancelAutomaticRetry(m.id)
                                MsgStatus.SENDING, MsgStatus.COMPRESSING ->
                                    if (m.dispatchToken.isEmpty()) db.messages().finishOutgoingRecovery(
                                        m.id, m.dispatchToken, MsgStatus.SEND_INTERRUPTED, m.recipientStatuses)
                            }
                            touched += m.convoId
                        }
                    }
                }
            }
            touched
        }
        canceledAlarms.forEach { runCatching { cancelAlarm(it) } }
        for (id in touched) refreshConversation(id, allowTrim = false)
        if (touched.isNotEmpty()) ChangeBus.ping()
    }

    fun applyChatFilterSoon() {
        scope.launch { runCatching { applyChatFilter() } }
    }

    suspend fun setChatFilterMode(mode: String) = updateChatFilter { prefs ->
        require(mode in ChatFilter.MODES)
        if (prefs.chatFilterMode != mode) prefs.chatFilterAsked = emptySet()
        prefs.chatFilterMode = mode
    }

    suspend fun toggleChatFilterCodes() = updateChatFilter { it.chatFilterCodes = !it.chatFilterCodes }
    suspend fun toggleChatFilterContacts() = updateChatFilter { it.chatFilterContacts = !it.chatFilterContacts }

    /** [entries]: chats, each as its members' addresses joined with "|". */
    suspend fun changeChatList(whitelist: Boolean, entries: Collection<String>, add: Boolean) = updateChatFilter { prefs ->
        var list = if (whitelist) prefs.chatWhitelist else prefs.chatBlacklist
        for (e in entries) list = if (add) ChatFilter.add(list, e, PhoneUtils::normalize)
            else ChatFilter.remove(list, e, PhoneUtils::normalize)
        if (whitelist) prefs.chatWhitelist = list else prefs.chatBlacklist = list
    }

    fun isOnChatList(whitelist: Boolean, c: ConversationEntity): Boolean {
        val prefs = Prefs.get(context)
        val key = ChatFilter.key(c.addresses, PhoneUtils::normalize)
        return (if (whitelist) prefs.chatWhitelist else prefs.chatBlacklist)
            .any { ChatFilter.key(it, PhoneUtils::normalize) == key }
    }

    private fun incomingProjection(convo: ConversationEntity, body: String, blocked: Boolean,
                                   current: MessagingPolicy = policy()): String =
        current.incoming(convo.addressList(), body, blocked, ::isLiveContact).code

    suspend fun refreshAllConversationSummaries() {
        db.conversations().all().forEach { refreshConversation(it.id) }
    }

    /** Pure Room snapshot: a later summary can never be overwritten by an
     * earlier independent read. Safe inside the owning message transaction.
     * No provider/file work, retention or external mutex under this lock. */
    internal suspend fun refreshConversationSummary(convoId: Long) = db.withTransaction {
        val convo = db.conversations().byId(convoId) ?: return@withTransaction
        val passed = if (convo.filtered) db.messages().newestPass(convoId) else null
        val newest = passed ?: db.messages().newest(convoId)
        val unread = if (passed != null) db.messages().unreadPassCount(convoId) else db.messages().unreadCount(convoId)
        val snippet = newest?.let { snippetFor(it) } ?: ""
        val date = newest?.date ?: convo.snippetDate
        val mine = newest?.isMine ?: false
        if (convo.snippet != snippet || convo.snippetDate != date ||
            convo.snippetIsMine != mine || convo.unreadCount != unread)
            db.conversations().updateSummary(convoId, snippet, date, mine, unread)
    }

    suspend fun refreshConversation(convoId: Long, allowTrim: Boolean = true) {
        refreshConversationSummary(convoId)
        if (allowTrim) maybeTrimConversation(convoId)
    }

    // One worker, a bounded exact dirty set and an overflow rescan. Each summary
    // is an independent short transaction; no presentation/retention work can
    // hold up a newly committed message. Startup reconciles interrupted commits.
    private val summaryLock = Any()
    private val dirtySummaries = LinkedHashSet<Long>()
    private var summaryRescan = false
    private val summarySignal = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val summaryWorker by lazy {
        scope.launch {
            for (signal in summarySignal) {
                while (true) {
                    val (rescan, ids) = synchronized(summaryLock) {
                        val all = summaryRescan
                        summaryRescan = false
                        val batch = dirtySummaries.take(32)
                        dirtySummaries.removeAll(batch.toSet())
                        all to batch
                    }
                    if (!rescan && ids.isEmpty()) break
                    val targets = try { if (rescan) db.conversations().all().map { it.id } else ids }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        synchronized(summaryLock) { summaryRescan = true }
                        break
                    }
                    for (id in targets) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        try { refreshConversationSummary(id) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { /* Durable rows remain; next refresh retries. */ }
                        kotlinx.coroutines.yield()
                    }
                    ChangeBus.ping()
                }
            }
        }
    }

    internal fun messageCommitted(convoId: Long) {
        if (convoId <= 0) return
        synchronized(summaryLock) {
            if (dirtySummaries.size < 1024) dirtySummaries.add(convoId)
            else summaryRescan = true
        }
        summaryWorker.start()
        summarySignal.trySend(Unit)
        scheduleCommittedRetention(convoId)
    }

    // Retention is a separate bounded queue; direct ingress never waits for
    // provider deletion or attachment storage after accepting an incoming row.
    private val retentionQueueLock = Any()
    private val dirtyRetention = LinkedHashSet<Long>()
    private var retentionRescan = false
    private val retentionSignal = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val retentionWorker by lazy {
        scope.launch {
            for (signal in retentionSignal) {
                while (true) {
                    val (rescan, batch) = synchronized(retentionQueueLock) {
                        val all = retentionRescan
                        retentionRescan = false
                        val ids = dirtyRetention.take(32)
                        dirtyRetention.removeAll(ids.toSet())
                        all to ids
                    }
                    if (!rescan && batch.isEmpty()) break
                    val ids = try { if (rescan) db.conversations().all().map { it.id } else batch }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { break }
                    for (id in ids) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        try { maybeTrimConversation(id) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { /* Exact durable victims remain retryable. */ }
                        kotlinx.coroutines.yield()
                    }
                    ChangeBus.ping()
                }
            }
        }
    }

    private fun scheduleCommittedRetention(convoId: Long) {
        if (!Prefs.get(context).autoDeleteOld) return
        synchronized(retentionQueueLock) {
            if (dirtyRetention.size < 1024) dirtyRetention.add(convoId)
            else retentionRescan = true
        }
        retentionWorker.start()
        retentionSignal.trySend(Unit)
    }

    internal fun reconcileSummariesAfterOpen() {
        synchronized(summaryLock) { summaryRescan = true }
        summaryWorker.start()
        summarySignal.trySend(Unit)
    }

    private suspend fun maybeTrimConversation(convoId: Long) {
        val prefs = Prefs.get(context)
        if (!prefs.autoDeleteOld || NotesChat.isNotes(db.conversations().byId(convoId))) return
        if (trimCompletedHistory(convoId, prefs.autoDeleteKeep)) {
            refreshConversation(convoId, allowTrim = false)
        }
    }

    private suspend fun trimCompletedHistory(convoId: Long, keep: Int): Boolean = withContext(Dispatchers.IO) {
        val prefs = Prefs.get(context)
        if (keep < 1 || !prefs.autoDeleteOld || prefs.autoDeleteKeep != keep) return@withContext false
        val messages = db.messages()
        val maxId = messages.retentionLatestId()
        var cursor = messages.retentionAnchor(convoId, maxId, keep - 1) ?: return@withContext false
        var changed = false
        while (prefs.autoDeleteOld && prefs.autoDeleteKeep == keep && !restoreInterlock.restoring) {
            val page = messages.retentionPage(convoId, maxId, cursor.date, cursor.id, 32)
            if (page.isEmpty()) break
            // Advance even if a locked, unread, or unwritable row was skipped.
            // A later pass can look again without this pass looping on it.
            cursor = page.last()
            for (candidate in page) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (!prefs.autoDeleteOld || prefs.autoDeleteKeep != keep || restoreInterlock.restoring) break
                val deleted = restoreInterlock.retain(false) {
                    com.shomer.messages.notify.NotificationHelper.deleteMessageContent(context) { withdraw ->
                        attachmentStorageMutex.withLock {
                            val removed = db.withTransaction {
                                if (!prefs.autoDeleteOld || prefs.autoDeleteKeep != keep) return@withTransaction null
                                val current = messages.retentionVictim(candidate.id) ?: return@withTransaction null
                                if (current.convoId != convoId || current.date != candidate.date ||
                                    !messages.stillBeyondRetention(convoId, maxId, current.date, current.id, keep - 1)
                                ) return@withTransaction null
                                val owned = db.parts().byMessage(current.id)
                                if (!deleteFromTelephony(current)) return@withTransaction null
                                db.parts().deleteByMessage(current.id)
                                db.elements().deleteByMessage(current.id)
                                messages.hardDelete(current.id)
                                current to owned
                            } ?: return@withLock false
                            withdraw(removed.first)
                            discardUnreferencedRetentionParts(removed.second, prefs)
                            true
                        }
                    }
                }
                changed = changed || deleted
            }
        }
        changed
    }

    /** Call only while holding attachmentStorageMutex and after deleting the durable references. */
    private suspend fun discardUnreferencedRetentionParts(parts: List<PartEntity>, prefs: Prefs) {
        val directParts = runCatching { File(context.filesDir, "parts").canonicalFile }.getOrNull() ?: return
        val admission = com.shomer.messages.ui.PrivateComposeAdmissionStore.journal(context)
        for (part in parts) {
            val file = runCatching { localAttachment(part) }.getOrNull() ?: continue
            if (db.parts().countByPath(part.filePath) == 0 &&
                (file.path == part.filePath || db.parts().countByPath(file.path) == 0)
            ) prefs.ifNoDraftPartReference(part.filePath) {
                prefs.ifNoDraftPartReference(file.path) {
                    // Only direct parts are admission keys; notes/archive
                    // paths have their independent Room/draft ownership.
                    if (file.parentFile == directParts)
                        admission.ifUnownedPart(file.name) { file.delete() }
                    else runCatching { file.delete() }.getOrDefault(false)
                }
            }
        }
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
        val skip = MsgStatus.isPendingSchedule(m.status) ||
            m.status == MsgStatus.NOTE ||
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
        if (!ReactionSettings.enabled(context) || m.body.isBlank() || m.filterCode.isNotBlank()) return null
        val parsed = ReactionParser.parse(m.body) ?: return null
        if (parsed.kind == ReactionParser.Kind.EDIT) return null
        val recent = db.messages().latest(m.convoId, 80).reversed()
        if (recent.isEmpty()) return null
        val parts = db.parts().visibleByMessages(recent.map { it.id }).groupBy { it.messageId }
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
        if (m.filterCode.isNotBlank()) return m.filterCode
        if (m.mmsIncomplete) return context.getString(com.shomer.messages.R.string.mms_incomplete)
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

    private suspend fun resolveSentDispatch(sent: ProviderMessageIdentity.Snapshot, recipient: String? = null) =
        MmsSentDispatchProof.resolve(db.dispatches().byProvider(true, sent.id, sent.fingerprint),
            sent, recipient, PhoneUtils::normalize)

    /** Legacy links may prevent twins when the complete row still matches, but
     * never become deletion authority retroactively. New links are exact stamps. */
    private suspend fun matchingMmsIdentity(
        snapshot: ProviderMessageIdentity.Snapshot, sender: String? = null, sentOnly: Boolean = false
    ): Boolean {
        val carrierId = snapshot.carrierId ?: return false
        if (snapshot.line < 0) return false
        val box = if (sentOnly) Telephony.Mms.MESSAGE_BOX_SENT else Telephony.Mms.MESSAGE_BOX_INBOX
        val type = if (sentOnly) 128 else 132
        val matches = runCatching {
            context.contentResolver.query(Telephony.Mms.CONTENT_URI, arrayOf("_id"),
                "m_id = ? AND sub_id = ? AND msg_box = ? AND m_type = ? AND _id != ?",
                arrayOf(carrierId, snapshot.line.toString(), box.toString(), type.toString(), snapshot.id.toString()),
                null)?.use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getLong(0)) }
            }
        }.getOrNull().orEmpty()
        if (sentOnly && matches.size != 1) return false
        for (id in matches) {
            val candidate = ProviderMessageIdentity.read(context, true, id) ?: continue
            if (candidate.carrierId != carrierId || candidate.line != snapshot.line) continue
            if (sentOnly) {
                if (!MmsSentDispatchProof.verifiedSent(candidate, carrierId, snapshot.line)) continue
                when (val proof = resolveSentDispatch(candidate)) {
                    is MmsSentDispatchProof.Result.Exact -> {
                        // Exact own-SIM echo may belong to any retained fan-out
                        // copy, not just the primary row. No legacy fallback
                        // when an ambiguous or PREPARED ledger claim exists.
                        if (db.messages().byId(proof.attempt.messageId)?.isMine == true) return true
                    }
                    MmsSentDispatchProof.Result.NoLedger -> {
                        val msg = linkedProviderRow(candidate) ?: continue
                        if (msg.isMine && candidate.matchesVerified(msg.providerFingerprint, expectedMine = true)) return true
                    }
                    MmsSentDispatchProof.Result.Refused -> Unit
                }
            } else {
                val msg = linkedProviderRow(candidate) ?: continue
                if (!msg.isMine && !MmsStub.isStub(msg.body) && msg.address == sender) return true
            }
        }
        return false
    }

    private suspend fun linkedProviderRow(snapshot: ProviderMessageIdentity.Snapshot): MessageEntity? {
        val candidates = db.messages().providerCandidates(snapshot.id, snapshot.isMms)
        candidates.firstOrNull { it.providerFingerprint == snapshot.fingerprint }?.let { return it }
        val legacy = candidates.filter { it.providerFingerprint == null && it.isMine != snapshot.isIncoming }
        if (legacy.isEmpty()) return null
        val date = snapshot.cells["date"]?.toLongOrNull() ?: return null
        if (!snapshot.isMms) {
            return legacy.singleOrNull { it.date == date && it.body == snapshot.cells["body"].orEmpty() &&
                it.address == snapshot.cells["address"] && (it.subId < 0 || it.subId == snapshot.line) }
        }
        if (!snapshot.canDelete || legacy.none { it.date / 1000 == date }) return null
        val type = if (snapshot.isIncoming) 137 else 151
        val addresses = runCatching {
            context.contentResolver.query(
                Uri.parse("content://mms/${snapshot.id}/addr"), arrayOf("address"), "type = ?",
                arrayOf(type.toString()), null
            )?.use { rows ->
                buildSet {
                    while (rows.moveToNext()) rows.getString(0)?.takeIf { it.isNotBlank() && it != "insert-address-token" }
                        ?.let { add(it.trim()) }
                }
            }
        }.getOrNull().orEmpty()
        return legacy.singleOrNull { it.date / 1000 == date && addresses.isNotEmpty() &&
            it.address.split('|').map(String::trim).toSet() == addresses &&
            (it.subId < 0 || it.subId == snapshot.line) }
    }

    // ============================== Incoming ==============================

    /** Store an incoming SMS. Also writes it to the system provider (default-app duty).
     *  Returns the stored message + its conversation, or null when the sender is number-blocked. */
    internal suspend fun withRestoreSmsWrite(write: () -> Unit) = smsInsertMutex.withLock { write() }

    suspend fun receiveSms(
        address: String, body: String, date: Long, subId: Int, sentAt: Long = 0L, pduDigest: String? = null,
        liveReceivedAt: Long? = null
    ): Pair<MessageEntity, ConversationEntity>? = withContext(Dispatchers.IO) {
        if (isNumberBlocked(address)) return@withContext null
        smsInsertMutex.withLock { receiveSmsLocked(address, body, date, subId, sentAt, pduDigest, liveReceivedAt) }
    }

    /** Durable admitted event. Recovery never creates a live-auto-reply permit. */
    internal suspend fun receiveQueuedSms(event: IncomingEvent, liveReceivedAt: Long?): Pair<MessageEntity, ConversationEntity>? =
        withContext(Dispatchers.IO) {
            if (!com.shomer.messages.sms.IncomingQueue.ownsRole(context)) error("SMS role unavailable")
            if (isNumberBlocked(event.address)) return@withContext null
            smsInsertMutex.withLock {
                val queued = db.incomingEvents().byId(event.id) ?: return@withLock null
                receiveSmsLocked(queued.address, queued.body, queued.receivedDate, queued.subId,
                    queued.sentDate, queued.digest, liveReceivedAt, queued)
            }
        }

    private suspend fun receiveSmsLocked(
        address: String, body: String, date: Long, subId: Int, sentAt: Long, pduDigest: String?,
        liveReceivedAt: Long?, event: IncomingEvent? = null
    ): Pair<MessageEntity, ConversationEntity>? {
        var localStoreReady = true
        try {
            if (pduDigest != null && db.messages().hasInboundPdu(pduDigest)) return null
        } catch (e: Exception) {
            if (!DatabaseRecovery.isOpenError(e)) throw e
            // Preserve delivery in the phone's SMS store even when this build
            // cannot open the private database. Without its PDU journal, keep
            // a possible extra copy rather than silently losing the text.
            localStoreReady = false
        }
        // A text to the device's own number can legitimately produce a
        // separate incoming row. Without an exact outgoing carrier identity,
        // don't drop it or claim delivery merely because the words match.

        // 1) system provider (OS compatibility)
        // Persist the provider handoff intent first. If killed while the
        // provider call is ambiguous, preserve local content but do NOT issue
        // another system insert or guess a link from body/time.
        val priorProviderId = event?.providerId
        val canInsertProvider = event == null || (!event.providerStarted &&
            db.incomingEvents().beginProvider(event.id) == 1)
        val telephonyId = if (!canInsertProvider) priorProviderId else try {
            val values = ContentValues().apply {
                put(Telephony.Sms.ADDRESS, address)
                put(Telephony.Sms.BODY, body)
                put(Telephony.Sms.DATE, date)
                // the network stamp: how a true re-delivery is recognised
                if (sentAt > 0L) put(Telephony.Sms.DATE_SENT, sentAt)
                put(Telephony.Sms.READ, 0)
                put(Telephony.Sms.SEEN, 0)
                put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
                if (subId >= 0) put("sub_id", subId)
            }
            val id = try {
                context.contentResolver.insert(Telephony.Sms.CONTENT_URI, values)
            } catch (e: IllegalArgumentException) {
                if (subId < 0) throw e
                values.remove("sub_id")
                context.contentResolver.insert(Telephony.Sms.CONTENT_URI, values)
            }
            id?.lastPathSegment?.toLongOrNull()
        } catch (_: Exception) { null }

        if (event != null && telephonyId != null)
            db.incomingEvents().rememberProvider(event.id, telephonyId)

        if (!localStoreReady) {
            com.shomer.messages.util.DiagLog.log(context, "sms-ingest",
                if (telephonyId != null) "local database unavailable; kept phone copy"
                else "local database unavailable; phone insertion failed")
            return null
        }

        // 2) our DB. Projection and archive state become visible together.
        val destination = getOrCreateConversation(listOf(address))
        val providerSnapshot = telephonyId?.let { ProviderMessageIdentity.read(context, false, it) }
        // We inserted this row ourselves. A provider may fill its own default
        // when sub_id was omitted; it is not authority to choose a line on
        // multi-SIM. Exact readback can only contradict an existing pin.
        val verifiedReadback = providerSnapshot?.takeIf {
            it.isIncoming && it.cells["date"]?.toLongOrNull() == date &&
                it.cells["address"] == address && it.cells["body"] == body
        }
        val providerConflict = IncomingSmsLinePolicy.readbackConflicts(subId, verifiedReadback?.line)
        val effectiveLine = if (providerConflict) IncomingSmsLinePolicy.UNVERIFIED else subId
        if (providerConflict) com.shomer.messages.util.DiagLog.log(context, "sms-ingest",
            "auto-reply receiving line rejected: CONFLICTING_PROVIDER")
        var noticeEvent = -1L
        val accepted = chatFilterMutex.withLock {
            db.withTransaction {
                val current = policy()
                val convo = refreshFilterFlags(db.conversations().byId(destination.id) ?: destination, current)
                val blocked = matchesKeyword(body, address)
                val code = incomingProjection(convo, body, blocked, current)
                val msg = MessageEntity(
                    convoId = convo.id, address = address, body = body, date = date,
                    isMine = false, status = MsgStatus.RECEIVED, read = false,
                    subId = effectiveLine, blockedByKeyword = blocked,
                    filterPass = code.isNotBlank(), filterCode = code,
                    telephonyId = verifiedReadback?.id, telephonyIsMms = false,
                    providerFingerprint = verifiedReadback?.fingerprint, inboundPduDigest = pduDigest
                )
                val inserted = db.messages().insert(msg)
                db.conversations().unarchiveForNewMessage(inserted)
                if (event != null) {
                    if (!blocked) noticeEvent = db.incomingEvents().admit(IncomingEvent(
                        eventKey = "notice:$inserted", kind = com.shomer.messages.sms.IncomingQueue.NOTICE,
                        providerId = inserted))
                    db.incomingEvents().remove(event.id)
                }
                refreshConversationSummary(convo.id)
                msg.copy(id = inserted) to convo
            }
        }
        messageCommitted(accepted.second.id)
        if (noticeEvent > 0) com.shomer.messages.sms.IncomingQueue.wakeNotice(context, noticeEvent, liveReceivedAt)
        // A committed live arrival, not notification/retention work, owns the
        // bounded auto-reply ticket. Imported rows never pass a live timestamp.
        if (liveReceivedAt != null) maybeAutoReply(accepted.second, accepted.first, liveReceivedAt)
        com.shomer.messages.ui.IncomingArrivals.record(context)
        extractElements(accepted.first.id, body)
        return accepted
    }

    // ============================== Auto-reply ==============================

    private val autoReplyMutex = Mutex()

    /** In-memory single-use grant tied to the exact live incoming message,
     * destination, configured reply and SIM. The durable row records that it
     * was automatic; after a crash it can never be used as a send exception. */
    private data class AutoReplyPermit(
        val source: MessageEntity,
        val sourceConversation: ConversationEntity,
        val destination: ConversationEntity,
        val sender: String,
        val text: String,
        val blocked: Boolean,
        val configuration: Map<String, *>,
        val fresh: () -> Boolean,
        val action: AutoReply.Decision
    )
    private val autoReplyPermits = HashMap<Long, AutoReplyPermit>() // chatFilterMutex owns it

    private fun autoReplyConfiguration(prefs: Prefs, sender: String): Map<String, *> {
        val keys = setOf("ar_enabled", "ar_mode", "ar_message", "ar_alt1", "ar_alt2",
            "ar_whitelist", "ar_blacklist", "ar_frequency", "ar_interval_value", "ar_interval_unit",
            "ar_delay_seconds", "ar_skip_groups", "ar_schedules", "ar_blocked_enabled",
            "ar_blocked_message", "ar_blocked_frequency", "ar_blocked_interval_value",
            "ar_blocked_interval_unit", "ar_blocked_delay_seconds", "ar_blocked_short_codes",
            "ar_off_${AutoReply.key(sender)}", "ar_msg_${AutoReply.key(sender)}")
        return prefs.sp.all.filterKeys { it in keys || it.startsWith("ar_off_") || it.startsWith("ar_msg_") }
    }

    private fun replyIsBlocked(convo: ConversationEntity): Boolean =
        !policy().allows(convo.addressList(), isContact = ::isLiveContact)

    private fun autoReplyReject(blocked: Boolean, reason: String) {
        com.shomer.messages.util.DiagLog.log(context, "auto-reply",
            "${if (blocked) "blocked" else "normal"} skipped: $reason")
    }

    private fun autoReplySourceProof(convo: ConversationEntity, msg: MessageEntity): String =
        com.shomer.messages.util.AutoReplyDispatchGate.token(
            convo.id, convo.convoKey, convo.addresses, convo.groupMode, convo.isGroup, convo.hidden,
            msg.id, msg.convoId, msg.address, msg.body, msg.date, msg.subId, msg.isMms,
            msg.telephonyId, msg.providerFingerprint, msg.inboundPduDigest)

    /** Synchronous ticket registration while the exact incoming broadcast
     * still owns the delivery. Never reconstruct this authorization from DB
     * recovery, and never store the original body/address/reply in an alarm. */
    private fun maybeAutoReply(convo: ConversationEntity, msg: MessageEntity, receivedAt: Long) {
        try {
            val prefs = Prefs.get(context)
            val blocked = replyIsBlocked(convo)
            // An allowed contact under an implicit whitelist rule is not a
            // blocked chat, even when the owner enabled only blocked replies.
            if (!(if (blocked) prefs.arBlockedEnabled else prefs.arEnabled)) {
                if (!blocked && prefs.arBlockedEnabled && prefs.chatFilterMode != ChatFilter.OFF)
                    autoReplyReject(blocked, "chat is allowed by active filter; normal channel off")
                return
            }
            val eligibility = AutoReply.eligibilityReason(prefs, convo, msg, blocked)
            if (eligibility != AutoReply.EligibilityReason.ELIGIBLE) return autoReplyReject(blocked, eligibility.name)
            val sender = msg.address.trim()
            if (!Sender.canUseSubscription(context, msg.subId)) return autoReplyReject(blocked, "receiving SIM or SMS role unavailable")
            if (restoreInterlock.restoring) return autoReplyReject(blocked, "restore in progress")
            val delayMs = AutoReply.delaySeconds(prefs, blocked).toLong() * 1000L
            val now = android.os.SystemClock.elapsedRealtime()
            if (!AutoReplyFreshness.canAccept(receivedAt, now, delayMs)) return autoReplyReject(blocked, "ingress deadline expired")
            AutoReplyAlarm.schedule(context, AutoReplyTicket(java.util.UUID.randomUUID().toString(),
                msg.id, convo.id, autoReplySourceProof(convo, msg),
                AutoReplyTicket.configurationProof(autoReplyConfiguration(prefs, sender)),
                blocked, receivedAt, delayMs, System.currentTimeMillis() - (now - receivedAt),
                AutoReplyAlarm.bootCount(context)))
        } catch (e: Exception) {
            com.shomer.messages.util.DiagLog.log(context, "auto-reply",
                "could not schedule automatic reply: ${e.javaClass.simpleName}")
        }
    }

    /** Both local timer and wake alarm have already consumed the same
     * durable single-use ticket. Recheck live source and configuration. */
    internal suspend fun fireAutoReply(ticket: AutoReplyTicket) {
        try {
            fun isFresh() = ticket.ready(android.os.SystemClock.elapsedRealtime(),
                System.currentTimeMillis(), AutoReplyAlarm.bootCount(context)) && !restoreInterlock.restoring
            val blocked = ticket.blocked
            if (!isFresh()) return autoReplyReject(blocked, "ticket expired or restore in progress")
            val prefs = Prefs.get(context)
            val msg = db.messages().byId(ticket.messageId) ?: return autoReplyReject(blocked, "source removed")
            val convo = db.conversations().byId(ticket.conversationId) ?: return autoReplyReject(blocked, "chat removed")
            if (autoReplySourceProof(convo, msg) != ticket.sourceProof) return autoReplyReject(blocked, "source identity changed")
            val eligibility = AutoReply.eligibilityReason(prefs, convo, msg, blocked)
            if (eligibility != AutoReply.EligibilityReason.ELIGIBLE) return autoReplyReject(blocked, eligibility.name)
            val requestedSender = msg.address.trim()
            val configuration = autoReplyConfiguration(prefs, requestedSender)
            if (AutoReplyTicket.configurationProof(configuration) != ticket.configurationProof)
                return autoReplyReject(blocked, "reply settings changed")
            autoReplyMutex.withLock {
                if (!isFresh()) return@withLock autoReplyReject(blocked, "reply deadline expired")
                val live = db.messages().byId(msg.id) ?: return@withLock autoReplyReject(blocked, "source removed")
                val current = db.conversations().byId(convo.id) ?: return@withLock autoReplyReject(blocked, "chat removed")
                if (!sameAutoReplySource(msg, live) || live.convoId != current.id || live.deletedAt != null ||
                    live.isMine || live.blockedByKeyword || current.hidden || NotesChat.isNotes(current) ||
                    current.isGroup != convo.isGroup || !current.matchesForwardTarget(convo))
                    return@withLock autoReplyReject(blocked, "source or chat changed")
                if (db.messages().newestForAutoReply(current.id)?.id != live.id)
                    return@withLock autoReplyReject(blocked, "newer message or reply")
                if (replyIsBlocked(current) != blocked) return@withLock autoReplyReject(blocked, "chat filter changed")
                if (!Sender.canUseSubscription(context, live.subId))
                    return@withLock autoReplyReject(blocked, "receiving SIM or SMS role unavailable")
                val liveEligibility = AutoReply.eligibilityReason(prefs, current, live, blocked)
                if (liveEligibility != AutoReply.EligibilityReason.ELIGIBLE)
                    return@withLock autoReplyReject(blocked, liveEligibility.name)
                val sender = live.address.trim()
                if (sender != requestedSender || autoReplyConfiguration(prefs, sender) != configuration)
                    return@withLock autoReplyReject(blocked, "sender or reply settings changed")
                if (isNumberBlocked(sender) || matchesKeyword(live.body, sender))
                    return@withLock autoReplyReject(blocked, "number or keyword blocked")
                val destination = if (current.isGroup) getOrCreateConversation(listOf(sender)) else current
                if (destination.isGroup || destination.hidden || NotesChat.isNotes(destination) ||
                    (!blocked && !outgoingAllowed(destination, listOf(sender), live.subId)))
                    return@withLock autoReplyReject(blocked, "destination not eligible")
                val action = AutoReply.decide(prefs, current, live, blocked)
                    ?: return@withLock autoReplyReject(blocked, "reply quota, cooldown, or no configured message")
                val permit = AutoReplyPermit(live, current, destination, sender, action.text,
                    blocked, configuration, ::isFresh, action)
                val evidence = ForwardWriteEvidence(
                    durableArm = { check(AutoReply.arm(prefs, action)) }
                )
                val queued = queueText(destination.id, action.text, null, requiredLine = live.subId,
                    exactRecipient = sender, explainBlocked = false, forwardTarget = destination,
                    evidence = evidence, autoReplyFresh = ::isFresh, autoReplyPermit = permit,
                    autoReplyAdmission = {
                        val latest = db.messages().byId(live.id)
                        val source = db.conversations().byId(current.id)
                        val target = db.conversations().byId(destination.id)
                        latest != null && source != null && target != null &&
                            sameAutoReplySource(msg, latest) && !source.hidden && !NotesChat.isNotes(source) &&
                            source.isGroup == current.isGroup && source.matchesForwardTarget(current) &&
                            replyIsBlocked(source) == blocked &&
                            !target.isGroup && !target.hidden && !NotesChat.isNotes(target) && target.matchesForwardTarget(destination) &&
                            target.addressList().singleOrNull()?.let(AutoReply::identity) == AutoReply.identity(sender) &&
                            AutoReply.senderForReply(prefs, source, latest, blocked) == sender &&
                            db.messages().newestForAutoReply(source.id)?.id == latest.id &&
                            !db.messages().hasOutboundAfter(source.id, target.id, latest.id, latest.date) &&
                            chooseOutgoingLine(latest.subId, explain = false) == latest.subId &&
                            !isNumberBlocked(sender) && !matchesKeyword(latest.body, sender) &&
                            autoReplyConfiguration(prefs, sender) == configuration &&
                            AutoReply.decide(prefs, source, latest, blocked) == action
                    })
                if (queued == null) autoReplyReject(blocked, "outbox admission refused")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            com.shomer.messages.util.DiagLog.log(
                context, "auto-reply", "send failed: ${e.javaClass.simpleName}")
        }
    }

    /** Does not use quota decide(): the committed source fence already owns
     * this single-use outbox row. Check live authorization and exclude only
     * itself from the cancel-if-user-replied check. */
    private suspend fun exactAutoReplyAllowed(m: MessageEntity, target: ConversationEntity,
                                             permit: AutoReplyPermit): Boolean {
        if (!permit.fresh() || m.body != permit.text || m.subId != permit.source.subId ||
            m.blockedAutoReply != permit.blocked || target.hidden || target.isGroup ||
            !target.matchesForwardTarget(permit.destination) ||
            m.address.split("|").singleOrNull()?.let(AutoReply::identity) != AutoReply.identity(permit.sender)) return false
        val prefs = Prefs.get(context)
        val live = db.messages().byId(permit.source.id) ?: return false
        val source = db.conversations().byId(live.convoId) ?: return false
        if (!sameAutoReplySource(permit.source, live) || live.deletedAt != null || source.hidden ||
            !source.matchesForwardTarget(permit.sourceConversation) || replyIsBlocked(source) != permit.blocked ||
            autoReplyConfiguration(prefs, permit.sender) != permit.configuration ||
            AutoReply.senderForReply(prefs, source, live, permit.blocked) != permit.sender ||
            isNumberBlocked(permit.sender) || matchesKeyword(live.body, permit.sender) ||
            db.messages().hasOutboundAfterExcept(source.id, target.id, live.id, live.date, m.id)) return false
        val newest = db.messages().newestForAutoReply(source.id)
        if (newest?.id != live.id && newest?.id != m.id) return false
        return permit.blocked || outgoingAllowed(target, listOf(permit.sender), m.subId)
    }

    // Read/notification/element metadata may change during the delay; the actual incoming message may not.
    private fun sameAutoReplySource(original: MessageEntity, live: MessageEntity): Boolean =
        !live.mmsIncomplete && original.id == live.id && original.convoId == live.convoId && original.address == live.address &&
            original.body == live.body && original.date == live.date && original.subId == live.subId &&
            original.isMms == live.isMms && original.telephonyId == live.telephonyId &&
            original.providerFingerprint == live.providerFingerprint && original.inboundPduDigest == live.inboundPduDigest

    /** True means the exact local payload is complete. A durable callback
     * intent carries the original manual/automatic decision across retries. */
    suspend fun notePersistedIncomingMms(messageUri: Uri, manualDownload: Boolean = false,
        expectedParts: Int? = null, newArrival: Boolean = false, liveReceivedAt: Long? = null,
        exactStubLocalId: Long? = null): Boolean {
        if (messageUri.scheme != "content" || messageUri.authority != "mms") return false
        val mmsId = messageUri.lastPathSegment?.toLongOrNull()?.takeIf { it > 0 } ?: return false
        return finishIncomingMms(mmsId, NativeMmsRead.noticeMode(manualDownload, newArrival), expectedParts,
            liveReceivedAt?.takeIf { newArrival && !manualDownload }, exactStubLocalId)
    }

    private suspend fun finishIncomingMms(mmsId: Long, callback: Int? = null, expectedParts: Int? = null,
        liveReceivedAt: Long? = null, exactStubLocalId: Long? = null): Boolean = withContext(Dispatchers.IO) {
        val source = ProviderMessageIdentity.read(context, true, mmsId) ?: return@withContext false
        if (!source.isIncoming || source.cells["m_type"]?.toIntOrNull() !=
            com.google.android.mms.pdu_alt.PduHeaders.MESSAGE_TYPE_RETRIEVE_CONF ||
            com.shomer.messages.util.BroadcastCopies.suppressed(context, source)
        ) return@withContext false
        val date = source.cells["date"]?.toLongOrNull()
            ?.takeIf { it in 1L..(Long.MAX_VALUE / 1000) }?.times(1000) ?: return@withContext false
        val fingerprint = source.fingerprint
        data class Notice(val msg: MessageEntity, val convo: ConversationEntity, val mode: Int, val eventId: Long)
        var notice: Notice? = null
        val complete = mmsIngestMutex.withLock {
            val ingested = if (callback == null) null else ingestMmsLocked(mmsId, date,
                Telephony.Mms.MESSAGE_BOX_INBOX, bulk = false, expectedFingerprint = fingerprint, expectedParts = expectedParts,
                exactStubLocalId = exactStubLocalId)
            val msg = (ingested?.first ?: linkedProviderRow(source))
                ?.takeIf { !it.isMine && !MmsStub.isStub(it.body) &&
                    it.providerFingerprint == fingerprint } ?: return@withLock false
            if (!ownsNativeMms(source)) return@withLock false
            if (msg.deletedAt != null) return@withLock !msg.mmsIncomplete
            if (callback != null) db.messages().rememberMmsNotice(msg.id, fingerprint, callback)
            if (msg.mmsIncomplete) return@withLock false
            if (callback != null || msg.mmsNoticeMode != 0) {
                notice = chatFilterMutex.withLock {
                    db.withTransaction {
                        val live = db.messages().byId(msg.id)?.takeIf {
                            it.providerFingerprint == fingerprint && it.convoId == msg.convoId && !it.mmsIncomplete
                        } ?: return@withTransaction null
                        val current = policy()
                        val convo = refreshFilterFlags(db.conversations().byId(live.convoId) ?: return@withTransaction null, current)
                        val code = incomingProjection(convo, live.body, live.blockedByKeyword, current)
                        db.messages().setFilterProjection(live.id, code)
                        val mode = live.mmsNoticeMode
                        if (mode == 0 || db.messages().claimIncomingNotice(live.id) != 1) return@withTransaction null
                        if (NativeMmsRead.newArrivalNotice(mode)) db.conversations().unarchiveForNewMessage(live.id)
                        val eventId = if (!live.blockedByKeyword && !NativeMmsRead.manualNotice(mode))
                            db.incomingEvents().admit(IncomingEvent(eventKey = "notice:${live.id}",
                                kind = com.shomer.messages.sms.IncomingQueue.NOTICE, providerId = live.id)) else -1L
                        Notice(live.copy(filterPass = code.isNotBlank(), filterCode = code), convo, mode, eventId)
                    }
                }
            }
            true
        }
        notice?.let { (msg, convo, mode, eventId) ->
            if (eventId > 0) com.shomer.messages.sms.IncomingQueue.wakeNotice(context, eventId, liveReceivedAt)
            // Persistent notice claims are not automatic-send credentials.
            // Only the exact complete, live automatic callback may register.
            if (callback == NativeMmsRead.NEW_AUTOMATIC && mode == NativeMmsRead.NEW_AUTOMATIC &&
                liveReceivedAt != null) maybeAutoReply(convo, msg, liveReceivedAt)
            messageCommitted(convo.id)
            // Notification intent was durably committed before this point.
        }
        complete
    }

    /** An explicit local retry never starts a second carrier transfer. */
    suspend fun retryIncompleteMms(localId: Long): Boolean = withContext(Dispatchers.IO) {
        val before = db.messages().byId(localId)?.takeIf { it.deletedAt == null && it.mmsIncomplete }
            ?: return@withContext false
        val id = before.telephonyId ?: return@withContext false
        val source = ProviderMessageIdentity.read(context, true, id)
            ?.takeIf { it.fingerprint == before.providerFingerprint } ?: return@withContext false
        mmsIngestMutex.withLock {
            val current = db.messages().byId(localId)
                ?.takeIf { it.deletedAt == null && it.mmsIncomplete && it.providerFingerprint == source.fingerprint }
            if (current != null) healExistingMms(current, source)
        }
        val complete = db.messages().byId(localId)?.let { !it.mmsIncomplete && it.deletedAt == null } == true
        if (complete && source.isIncoming && finishIncomingMms(id)) MmsPushReceiver.finishLocalRecovery(context, id)
        complete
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

    internal suspend fun verifiedOwnNumbersForRestore(): Set<String> =
        withContext(Dispatchers.IO) { simOwnNumbers }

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

    /** MMS subject, charset-decoded. Many senders put the actual message text here. */
    private fun mmsSubject(mmsId: Long): String {
        return try {
            context.contentResolver.query(
                Uri.parse("content://mms"), arrayOf("sub", "sub_cs", "_id"),
                "_id = ?", arrayOf(mmsId.toString()), null
            )?.use { c ->
                if (!c.moveToFirst() || c.getLong(2) != mmsId) return ""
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
    suspend fun ingestMms(
        mmsId: Long, dateMs: Long, msgBox: Int, bulk: Boolean = false, repairOnly: Boolean = false,
        forceStub: Boolean = false
    ): Pair<MessageEntity, ConversationEntity>? = withContext(Dispatchers.IO) {
        mmsIngestMutex.withLock { ingestMmsLocked(mmsId, dateMs, msgBox, bulk, repairOnly, forceStub) }
    }

    private suspend fun ingestMmsLocked(
        mmsId: Long, dateMs: Long, msgBox: Int, bulk: Boolean, repairOnly: Boolean = false,
        forceStub: Boolean = false, expectedFingerprint: String? = null, expectedParts: Int? = null,
        exactStubLocalId: Long? = null
    ): Pair<MessageEntity, ConversationEntity>? = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        // Read flags and all identity cells from the very same provider cursor.
        val importing = repairOnly || bulk
        val imported = if (importing) ProviderMessageIdentity.readMmsForImport(context, mmsId)
            ?: return@withContext null else null
        val snapshot = imported?.identity ?: ProviderMessageIdentity.read(context, true, mmsId)
            ?: return@withContext null
        if (expectedFingerprint != null && snapshot.fingerprint != expectedFingerprint) return@withContext null
        if (snapshot.cells["msg_box"]?.toIntOrNull() != msgBox ||
            msgBox == Telephony.Mms.MESSAGE_BOX_DRAFTS) return@withContext null
        val readAtSnapshot = imported?.read == true
        val providerDateMs = snapshot.cells["date"]?.toLongOrNull()
            ?.takeIf { it in 1L..(Long.MAX_VALUE / 1000) }?.times(1000) ?: dateMs
        val isMine = !snapshot.isIncoming
        if (isMine && reconcileOutgoingProvider(snapshot)) return@withContext null
        if (com.shomer.messages.util.BroadcastCopies.suppressed(context, snapshot)) return@withContext null
        if (isMine && com.shomer.messages.util.BroadcastCopies.messageIdFor(context, snapshot) != null)
            return@withContext null

        // Uncorrelated email delivery notices are ordinary inbox items. An
        // address label is not a receipt for any one outgoing message.
        // the content observer and the MMS receiver can both try to ingest the same
        // message; the loser of that race used to create a blank duplicate. Ingest
        // each telephony row exactly once — and if the first pass caught it before
        // its text parts were written (blank body), heal it now instead.
        linkedProviderRow(snapshot)?.let { existing ->
            if (repairOnly || existing.deletedAt != null) return@withContext null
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
            val recovery = if (expectedParts != null && existing.providerFingerprint == snapshot.fingerprint &&
                existing.mmsExpectedParts < 0) {
                db.messages().requireMmsParts(existing.id, snapshot.fingerprint, expectedParts)
                existing.copy(mmsExpectedParts = expectedParts, mmsIncomplete = true)
            } else existing
            healExistingMms(recovery, snapshot)
            return@withContext null
        }

        // not downloaded yet (notification-ind): show a placeholder, not a blank row
        val mType = snapshot.cells["m_type"]?.toIntOrNull() ?: 0
        if (!isMine && mType == 132 && expectedFingerprint == null &&
            MmsPushReceiver.deferObserverPayload(context, snapshot)) return@withContext null
        val trId = snapshot.cells["tr_id"]
        val location = snapshot.cells["ct_l"]
        val receivingSim = snapshot.line
        val strictContent = bulk && MmsContentPolicy.payloadType(mType)
        val carrierCopies = if (!trId.isNullOrBlank())
            MmsPushReceiver.copies(context, receivingSim, location, trId) else emptyList()
        if (repairOnly && !RepairImportPolicy.isCompletedMms(mType, msgBox)) return@withContext null
        if (mType == 130) {
            if (carrierCopies.any { it.type == 132 }) return@withContext null
            // Opening a bulk import/restore is authorization for local reads only.
            // No active download: show the same tappable row as manual mode,
            // including automatic failures, exhausted retry budget and unknown SIM.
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

        // addresses
        val from = ArrayList<String>()
        val to = ArrayList<String>()
        try {
            val cursor = resolver.query(
                Uri.parse("content://mms/$mmsId/addr"),
                arrayOf("address", "type"), null, null, null
            )
            if (strictContent && cursor == null) error("Phone MMS store returned no content cursor")
            cursor?.use { c ->
                while (c.moveToNext()) {
                    val addr = c.getString(0) ?: continue
                    if (addr.isBlank() || addr == "insert-address-token") continue
                    when (c.getInt(1)) {
                        137 -> from.add(addr)
                        151 -> to.add(addr)
                    }
                }
            }
        } catch (e: Exception) {
            if (strictContent || e is CancellationException) throw e
        }

        // A self-echo needs both an exact carrier ID on this line and a
        // sender from an actual SIM; learned or ambiguous addresses prove nothing.
        val wireSender = from.singleOrNull()
        if (!isMine && mType == 132 && wireSender != null &&
            PhoneUtils.normalize(wireSender) in simOwnNumbers &&
            matchingMmsIdentity(snapshot, sentOnly = true)
        ) return@withContext null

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

        val parts = if (MmsContentPolicy.payloadType(mType)) readNativeMms(snapshot) else null
        val bodyText = if (notDownloaded) MmsStub.pendingBody()
            else parts?.body ?: mmsSubject(mmsId)

        // Addresses/text/subject came from child queries. If the parent moved,
        // vanished or changed in the meantime, don't publish a blended row.
        val current = if (importing) ProviderMessageIdentity.readForImport(context, true, mmsId)
            else ProviderMessageIdentity.read(context, true, mmsId)
        if (current != snapshot) {
            if (importing) error("Phone MMS row changed while reading content")
            return@withContext null
        }

        val convo = when {
            participants == listOf("Unknown") -> unresolvedMmsConversation(mmsId)
            participants.size > 1 -> routeProviderGroup(participants)
            else -> getOrCreateConversation(participants)
        }
        val blocked = !isMine && !notDownloaded && matchesKeyword(bodyText, from.firstOrNull() ?: "")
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

        // Different carrier IDs, or no verified PDU identity, are distinct.
        // Never guess an outgoing link from identical captions, time or blank text.
        if (!isMine && mType == 132 && wireSender != null &&
            matchingMmsIdentity(snapshot, sender = wireSender)
        ) return@withContext null
        // received MMS start unread; our own sent MMS are read
        // Only a unique, exact same-line/location/transaction indication and
        // payload may replace a previously shown local placeholder.
        val replacement = if (!isMine && mType == 132 &&
            carrierCopies.filter { it.type == 132 }.singleOrNull()?.id == mmsId) {
            carrierCopies.filter { it.type == 130 }.singleOrNull()?.id?.let { oldId ->
                ProviderMessageIdentity.read(context, true, oldId)?.takeIf { old ->
                    old.isIncoming && old.cells["m_type"] == "130" && old.line == receivingSim &&
                        old.cells["ct_l"] == location && old.cells["tr_id"].orEmpty() == trId.orEmpty()
                }?.let { old ->
                    db.messages().providerCandidates(oldId, true).singleOrNull {
                        it.providerFingerprint == old.fingerprint && MmsStub.isStub(it.body)
                    }
                }
            }
        } else null
        val fixed = MessageEntity(
            convoId = convo.id, address = senderAddress, body = bodyText, date = providerDateMs,
            isMine = isMine, status = status, read = isMine || readAtSnapshot,
            isMms = true, blockedByKeyword = blocked, subId = snapshot.line,
            telephonyId = mmsId, telephonyIsMms = true, providerFingerprint = snapshot.fingerprint,
            mmsIncomplete = !notDownloaded, mmsExpectedParts = expectedParts ?: -1,
            mmsTransferState = MmsTransferState.NONE,
            elementsExtracted = notDownloaded
        )
        val id = chatFilterMutex.withLock {
            db.withTransaction {
                refreshFilterFlags(db.conversations().byId(convo.id) ?: convo, policy())
                val live = replacement?.let { db.messages().byId(it.id) }?.takeIf {
                    it.providerFingerprint == replacement?.providerFingerprint && MmsStub.isStub(it.body)
                }
                if (exactStubLocalId != null && (live == null || live.id != exactStubLocalId || live.deletedAt != null))
                    return@withTransaction null
                if (live == null) db.messages().insert(fixed)
                else {
                    db.messages().update(fixed.copy(id = live.id, locked = live.locked,
                        deletedAt = live.deletedAt, read = false))
                    live.id
                }
            }
        } ?: return@withContext null
        if (!bulk) {
            messageCommitted(convo.id)
            if (replacement != null && replacement.convoId != convo.id) messageCommitted(replacement.convoId)
        }
        if (notDownloaded && !bulk && !forceStub && Prefs.get(context).autoDownloadMms)
            MmsPushReceiver.startAutomatic(context, mmsId)
        if (!isMine) {
            com.shomer.messages.util.DiagLog.log(
                context, "mms-ingest",
                "ingested tid=$mmsId mtype=$mType msg=$id convo=${convo.id} " +
                    "senders=${from.size} recipients=${to.size} participants=${participants.size}"
            )
        }

        val complete = parts != null && saveNativeMmsParts(fixed.copy(id = id), snapshot, parts)
        var code = ""
        if (complete) chatFilterMutex.withLock {
            db.withTransaction {
                db.messages().setMmsIncomplete(id, snapshot.fingerprint, false)
                if (!isMine) {
                    val current = policy()
                    val liveConvo = refreshFilterFlags(db.conversations().byId(convo.id) ?: convo, current)
                    code = incomingProjection(liveConvo, bodyText, blocked, current)
                    db.messages().setFilterProjection(id, code)
                }
            }
        }
        if (!bulk && !fixed.isMine && (complete || notDownloaded))
            com.shomer.messages.ui.IncomingArrivals.record(context)
        if (!notDownloaded) extractElements(id, bodyText)
        // bulk import (restore / re-import): the per-chat summary is done ONCE
        // per chat at the end, and the screens are pinged once — doing it per
        // message made every open screen reload on each MMS
        if (!bulk) messageCommitted(convo.id)
        return@withContext Pair(fixed.copy(id = id, mmsIncomplete = !notDownloaded && !complete,
            filterPass = code.isNotBlank(), filterCode = code), db.conversations().byId(convo.id) ?: convo)
    }

    private data class RawPart(val id: Long, val ct: String, val name: String, val text: String?)
    private data class NativeMms(val manifest: List<RawPart>?, val body: String, val readable: Boolean)

    /** Verify the physical parent, not merely the selected part ID. */
    private fun ownsNativeMms(source: ProviderMessageIdentity.Snapshot) =
        ProviderMessageIdentity.readMmsForImport(context, source.id)?.identity == source

    private fun nativeManifest(source: ProviderMessageIdentity.Snapshot): List<RawPart>? {
        return try {
            if (!ownsNativeMms(source)) return null
            context.contentResolver.query(Uri.parse("content://mms/part"),
                arrayOf("_id", "mid", "ct", "name", "cl", "text"), "mid = ?",
                arrayOf(source.id.toString()), "_id ASC")?.use { c ->
                val rows = ArrayList<RawPart>()
                val ids = HashSet<Long>()
                while (c.moveToNext()) {
                    val id = if (c.isNull(0)) 0L else c.getLong(0)
                    if (c.isNull(1) || c.getLong(1) != source.id ||
                        !NativeMmsRead.acceptPart(id, rows.size, ids)) return null
                    val ct = c.getString(2).orEmpty()
                    val text = c.getString(5)
                    if (ct.isBlank() || (text?.length ?: 0) > NativeMmsRead.MAX_TEXT) return null
                    rows.add(RawPart(id, ct, c.getString(3) ?: c.getString(4) ?: "part_$id", text))
                }
                rows.sortedBy { it.id }
            }?.takeIf { ownsNativeMms(source) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** Collection selection is not sufficient to prove the single-part URI
     * still refers to the same child immediately before and after its read. */
    private fun ownsNativePart(source: ProviderMessageIdentity.Snapshot, part: RawPart): Boolean =
        ownsNativeMms(source) && context.contentResolver.query(
            Uri.parse("content://mms/part/${part.id}"), arrayOf("_id", "mid", "ct"),
            null, null, null)?.use { row ->
            row.moveToFirst() && !row.isNull(0) && !row.isNull(1) &&
                row.getLong(0) == part.id && row.getLong(1) == source.id &&
                row.getString(2) == part.ct && !row.moveToNext()
        } == true

    private fun readNativePart(source: ProviderMessageIdentity.Snapshot, part: RawPart,
                               output: java.io.OutputStream, limit: Long): Long? {
        if (!ownsNativePart(source, part)) return null
        val fd = context.contentResolver.openAssetFileDescriptor(
            Uri.parse("content://mms/part/${part.id}"), "r") ?: return null
        return fd.use {
            val length = it.length
            if (length !in 1L..limit) return null
            val copied = it.createInputStream().use { stream ->
                NativeMmsRead.copy(stream, output, length, limit)
            }
            length.takeIf { copied && ownsNativePart(source, part) }
        }
    }

    private fun nativeMmsSize(source: ProviderMessageIdentity.Snapshot): Long? = try {
        context.contentResolver.query(ProviderMessageIdentity.uri(true, source.id), arrayOf("_id", "m_size"),
            null, null, null)?.use { row ->
            if (row.moveToFirst() && row.getLong(0) == source.id && !row.isNull(1)) row.getLong(1) else null
        }
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    private fun readNativeMms(source: ProviderMessageIdentity.Snapshot): NativeMms {
        val rows = nativeManifest(source)
        val subject = mmsSubject(source.id)
        val text = ArrayList<String>()
        var left = NativeMmsRead.MAX_TEXT
        var readable = NativeMmsRead.hasPayload(rows?.map { MmsContentPolicy.partKind(it.ct) }.orEmpty(),
            subject, nativeMmsSize(source))
        for (p in rows.orEmpty()) {
            val kind = MmsContentPolicy.partKind(p.ct)
            if (!NativeMmsRead.isBodyText(kind)) continue
            try {
                val value = p.text ?: java.io.ByteArrayOutputStream().let { out ->
                    if (readNativePart(source, p, out, left.toLong()) == null) null
                    else out.toString(Charsets.UTF_8.name())
                }
                if (value == null || value.length > left) readable = false
                else {
                    left -= value.length
                    // Android providers can store HTML as inline text. Use
                    // its plain representation; never render an HTML page.
                    val plain = if (kind == "text/html") androidx.core.text.HtmlCompat.fromHtml(
                        value, androidx.core.text.HtmlCompat.FROM_HTML_MODE_LEGACY
                    ).toString() else value
                    if (plain.length > value.length) {
                        val expansion = plain.length - value.length
                        if (expansion > left) {
                            readable = false
                            continue
                        }
                        left -= expansion
                    }
                    if (plain.isNotBlank()) text.add(plain)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                readable = false
            }
        }
        if (rows == null) readable = false
        val body = text.joinToString("\n")
        val withSubject = if (subject.isBlank() || body.contains(subject)) body
            else if (body.isBlank()) subject else "$subject\n$body"
        return NativeMms(rows, withSubject, readable)
    }

    private suspend fun saveNativeMmsParts(msg: MessageEntity, source: ProviderMessageIdentity.Snapshot,
                                           content: NativeMms): Boolean = attachmentStorageMutex.withLock {
        val all = content.manifest ?: return@withLock false
        val binaries = all.filter {
            val kind = MmsContentPolicy.partKind(it.ct)
            kind != "application/smil" && !NativeMmsRead.isBodyText(kind)
        }
        val existing = db.parts().byMessage(msg.id)
        // Never guess correspondence for app-created or restored attachments.
        if (existing.any { !MmsContentPolicy.managedPart(File(it.filePath).name, msg.id) }) return@withLock false
        val dir = File(context.filesDir, "parts").apply { mkdirs() }
        var complete = content.readable && NativeMmsRead.matchesPduCount(msg.mmsExpectedParts, all.size)
        var left = NativeMmsRead.MAX_BYTES
        for (p in binaries) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            var pending: File? = null
            var unpublished: File? = null
            try {
                val prefix = "m${msg.id}_p${p.id}"
                val matches = existing.filter { MmsContentPolicy.copiedPart(File(it.filePath).name, msg.id, p.id) }
                if (matches.size > 1) {
                    complete = false
                    continue
                }
                val old = matches.singleOrNull()
                val temp = File.createTempFile(".mms-ingest-", ".pending", dir)
                pending = temp
                val length = temp.outputStream().use { readNativePart(source, p, it, left) }
                if (length == null) {
                    complete = false
                    continue
                }
                left -= length
                if (old?.let(::localAttachment)?.let { it.length() == length && it.inputStream().use { a ->
                        temp.inputStream().use { b -> NativeMmsRead.sameBytes(a, b, length) }
                    } } == true) continue
                val sniff = if (p.ct.startsWith("audio", true) || p.ct.contains("octet", true) ||
                    p.ct.contains("qcelp", true) || p.ct.contains("qcp", true) ||
                    p.name.substringAfterLast('.').lowercase() in setOf("qcp", "amr", "3gp", "dat"))
                    com.shomer.messages.util.AudioSniff.sniff(temp) else null
                val ext = sniff?.first ?: extensionFor(p.ct, p.name)
                val mime = sniff?.second ?: p.ct
                val base = File(dir, "$prefix$ext")
                val file = if (base.exists()) File(dir, "${prefix}_repair${System.nanoTime()}$ext") else base
                if (!ownsNativePart(source, p) || !temp.renameTo(file)) {
                    complete = false
                    continue
                }
                unpublished = file
                val dims = imageDims(mime, file.absolutePath)
                db.withTransaction {
                    val current = db.messages().byId(msg.id)
                    if (current?.providerFingerprint != source.fingerprint || current?.deletedAt != null)
                        throw MissingMessageAttachment()
                    if (old == null) db.parts().insert(PartEntity(messageId = msg.id, mimeType = mime,
                        filePath = file.absolutePath, fileName = p.name, size = length,
                        width = dims.first, height = dims.second))
                    else {
                        db.parts().updateFile(old.id, file.absolutePath, mime, p.name, length)
                        db.parts().setDims(old.id, dims.first, dims.second)
                    }
                }
                unpublished = null
                if (old != null && old.filePath != file.absolutePath &&
                    db.parts().countByPath(old.filePath) == 0) {
                    val previous = File(old.filePath)
                    if (previous.canonicalFile.parentFile == dir.canonicalFile &&
                        MmsContentPolicy.copiedPart(previous.name, msg.id, p.id)) previous.delete()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                complete = false
            } finally {
                pending?.delete()
                // A cancelled Room call can have committed before returning.
                unpublished?.let { candidate ->
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        try {
                            if (db.parts().countByPath(candidate.absolutePath) == 0) candidate.delete()
                        } catch (_: Exception) { /* Preserve when commit status is unknown. */ }
                    }
                }
            }
        }
        val saved = db.parts().byMessage(msg.id)
        complete && saved.size == binaries.size && nativeManifest(source) == all
    }

    /** Reconcile the same exact physical provider row after late writes. */
    private suspend fun healExistingMms(existing: MessageEntity, source: ProviderMessageIdentity.Snapshot) {
        val mmsId = source.id
        val type = source.cells["m_type"]?.toIntOrNull() ?: 0
        val threadId = try {
            context.contentResolver.query(ProviderMessageIdentity.uri(true, mmsId), arrayOf("_id", "thread_id"),
                null, null, null)?.use { if (it.moveToFirst() && it.getLong(0) == mmsId) it.getLong(1) else 0L } ?: 0L
        } catch (e: CancellationException) { throw e } catch (_: Exception) { 0L }
        val resolver = context.contentResolver
        // Loose legacy matches cannot supply child ownership for recovery.
        if (!MmsContentPolicy.payloadType(type) || existing.providerFingerprint != source.fingerprint) return
        var changed = false
        if (existing.mmsIncomplete || MmsStub.isStub(existing.body)) {
            val content = readNativeMms(source)
            val countBefore = db.parts().byMessage(existing.id).size
            val complete = saveNativeMmsParts(existing, source, content)
            if (!ownsNativeMms(source)) return
            // Never replace available text with a smaller incomplete subset.
            val body = NativeMmsRead.repairedBody(existing.body, content.body, complete)
            if (body != existing.body || complete == existing.mmsIncomplete) {
                db.withTransaction {
                    if (body != existing.body) {
                        db.messages().updateBody(existing.id, body)
                        db.messages().setFilterProjection(existing.id, "")
                        if (!existing.isMine && !existing.blockedByKeyword && matchesKeyword(body, existing.address))
                            db.messages().blockByKeyword(existing.id)
                    }
                    db.messages().setMmsIncomplete(existing.id, source.fingerprint, !complete)
                }
                if (body != existing.body) extractElements(existing.id, body)
                changed = true
            }
            if (db.parts().byMessage(existing.id).size != countBefore) changed = true
        }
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
            chatFilterMutex.withLock {
                db.withTransaction {
                    val live = db.messages().byId(existing.id) ?: return@withTransaction
                    if (!live.isMine) {
                        val current = policy()
                        val c = db.conversations().byId(live.convoId) ?: return@withTransaction
                        val fresh = refreshFilterFlags(c, current)
                        val code = if (!live.mmsIncomplete && !MmsStub.isStub(live.body))
                            incomingProjection(fresh, live.body, live.blockedByKeyword, current) else ""
                        db.messages().setFilterProjection(live.id, code)
                    }
                }
            }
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
        insertConversation(convo)
    }

    private fun extensionFor(mime: String, name: String): String {
        // sender-supplied filename extension first, then the mime map — which
        // now covers mp3/ogg/wav/etc instead of dumping them to ".bin"
        val fromName = name.substringAfterLast('.', "")
        if (NativeMmsRead.safeExtension(fromName)) return ".$fromName"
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
        extractElementsExact(messageId, body)
    }

    private suspend fun extractElementsExact(messageId: Long, body: String): Boolean {
        return try {
            // Carrier markers (including older restored marker text) are
            // never searchable elements. Keep exact body revalidation and
            // atomic cleanup so a racing payload cannot lose its extraction.
            val items = if (MmsStub.isStub(body)) emptyList()
                else withContext(Dispatchers.Default) { ElementExtractor.extract(messageId, body) }
            db.withTransaction {
                val current = db.messages().byId(messageId) ?: return@withTransaction true
                if (current.body != body) return@withTransaction false
                db.elements().deleteByMessage(messageId)
                if (items.isNotEmpty()) db.elements().insertAll(items)
                db.messages().markExtracted(messageId)
                true
            }
        } catch (e: CancellationException) { throw e }
          catch (_: Exception) { false }
    }

    private val elementWorkerRunning = java.util.concurrent.atomic.AtomicBoolean()
    /** Bounded progress: one worker, no hot loop on a permanently unreadable row. */
    fun runElementBacklog() {
        if (!elementWorkerRunning.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (db.messages().extractionBacklog() > 0) {
                    val chunk = db.messages().needingExtraction(200)
                    if (chunk.isEmpty()) break
                    var progress = 0
                    for (m in chunk) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        if (extractElementsExact(m.id, m.body)) progress++
                        kotlinx.coroutines.yield()
                    }
                    if (progress == 0) break
                    kotlinx.coroutines.delay(10)
                }
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { /* Next startup/direct extraction can retry. */ }
            finally { elementWorkerRunning.set(false) }
        }
    }

    // ============================== Sending ==============================

    /** Remove only the selected line's verified own address from native group MMS.
     * Explicit broadcast lists are left unchanged; learned numbers are never send authority. */
    private fun sendTargets(convo: ConversationEntity, line: Int = -1): List<String> {
        val all = convo.addressList()
        if (!convo.isGroup || convo.groupMode != GroupMode.GROUP_MMS) return all
        val (phone, country) = Sender.verifiedOwnNumber(context, line) ?: return all
        fun canonical(value: String) = com.shomer.messages.util.AddressIdentity.canonical(value) {
            if (country.length != 2) null
            else runCatching { android.telephony.PhoneNumberUtils.formatNumberToE164(it, country.uppercase(java.util.Locale.ROOT)) }.getOrNull()
        }
        val own = canonical(phone)
        if (own.isBlank()) return all
        return all.filter { canonical(it) != own }.ifEmpty { all }
    }

    private fun outgoingAllowed(convo: ConversationEntity, addresses: List<String>, line: Int,
                                current: MessagingPolicy = policy()): Boolean {
        if (NotesChat.isNotes(convo)) return true
        val frozen = addresses.filter { it.isNotBlank() }
        val sameAsCurrent = PhoneUtils.convoKey(frozen) == PhoneUtils.convoKey(sendTargets(convo, line))
        val logical = if (sameAsCurrent) convo.addressList() else frozen
        return current.allows(logical, frozen, ::isLiveContact)
    }

    private fun allowOutgoingOrExplain(convo: ConversationEntity, addresses: List<String>, line: Int,
                                      explain: Boolean = true): Boolean {
        val ok = outgoingAllowed(convo, addresses, line)
        if (!ok && explain) explainSendBlock(com.shomer.messages.R.string.send_chat_filtered)
        return ok
    }

    private fun textUsesMms(text: String, addresses: List<String>, convo: ConversationEntity, line: Int): Boolean {
        val segments = runCatching { Sender.managerForOutgoing(context, line).divideMessage(text)?.size ?: 1 }
            .getOrDefault(1)
        return DispatchPolicy.wantsMms(addresses, segments,
            com.shomer.messages.util.CarrierMms.smsToMmsThreshold(context, line),
            convo.isGroup && convo.groupMode == GroupMode.GROUP_MMS)
    }

    private fun explainSendBlock(reason: Int) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            com.shomer.messages.ui.DsmsToast.makeText(
                context, reason, android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun chooseOutgoingLine(required: Int? = null, explain: Boolean = true): Int? {
        val reason: Int
        if (!Sender.hasOutgoingRole(context)) {
            reason = com.shomer.messages.R.string.send_requires_sms_role
        } else if (required != null) {
            if (Sender.canUseSubscription(context, required)) return required
            reason = com.shomer.messages.R.string.send_original_sms_sim_unavailable
        } else {
            Sender.resolveSubscription(context)?.let { return it }
            reason = com.shomer.messages.R.string.send_select_sms_sim
        }
        if (explain) explainSendBlock(reason)
        return null
    }

    private fun ConversationEntity.withSendMode(override: Int?): ConversationEntity =
        if (isGroup && (override == GroupMode.BROADCAST || override == GroupMode.GROUP_MMS))
            copy(groupMode = checkNotNull(override)) else this

    private fun ConversationEntity.matchesForwardTarget(expected: ConversationEntity?): Boolean =
        expected == null || (!hidden && id == expected.id && convoKey == expected.convoKey &&
            addresses == expected.addresses && groupMode == expected.groupMode &&
            (!NotesChat.isNotes(this) || NotesChat.enabled(context)))

    /** An existing thread's explicit editor freezes its logical recipients and group mode.
     * Unlike a forward target, a user-authorized hidden-chat editor is still valid. */
    internal data class ThreadSendRoute(val recipients: List<String>, val mode: Int)
    private fun ConversationEntity.matchesThreadRoute(route: ThreadSendRoute?): Boolean =
        route == null || (addressList() == route.recipients && groupMode == route.mode)

    /** The forward result describes durable local acceptance, not carrier delivery. */
    internal suspend fun queueForward(
        destination: ConversationEntity, text: String, attachments: List<Triple<String, String, String>>,
        evidence: ForwardWriteEvidence,
    ): Long? = withContext(Dispatchers.IO) {
        if (attachments.isEmpty()) queueText(destination.id, text, null, forwardTarget = destination, evidence = evidence)
        else queueAttachment(destination.id, text, attachments, null, forwardTarget = destination, evidence = evidence)
    }

    /**
     * Compose's carrier-only write hook. The admission owner is responsible
     * for the private editor and original file custody. A Notes destination
     * must use a separate transactional note admission, never the forward
     * path which adopts and deletes its temporary input files.
     */
    internal suspend fun queueComposeCarrier(
        convoId: Long, text: String, attachments: List<Triple<String, String, String>>,
        groupModeOverride: Int?, evidence: LocalAdmissionEvidence,
        threadRoute: ThreadSendRoute? = null,
    ): Long? = withContext(Dispatchers.IO) {
        if (attachments.isEmpty()) queueText(convoId, text, groupModeOverride,
            evidence = evidence, carrierOnly = true, threadRoute = threadRoute)
        else queueAttachment(convoId, text, attachments, groupModeOverride,
            evidence = evidence, carrierOnly = true, threadRoute = threadRoute)
    }

    /** One Compose write, regardless of carrier, scheduling, or the local Notes destination. */
    internal suspend fun queueComposeAdmission(
        convoId: Long, text: String, attachments: List<Triple<String, String, String>>,
        groupModeOverride: Int?, sendAt: Long?, evidence: LocalAdmissionEvidence,
        threadRoute: ThreadSendRoute? = null,
    ): Long? = withContext(Dispatchers.IO) {
        val target = db.conversations().byId(convoId) ?: return@withContext null
        if (!target.matchesThreadRoute(threadRoute)) return@withContext null
        if (sendAt != null && attachments.isNotEmpty()) return@withContext null
        if (NotesChat.isNotes(target)) {
            val id = NotesChat.saveFromCompose(context, db, convoId, text, attachments, evidence)
                ?: return@withContext null
            messageCommitted(convoId)
            scope.launch { if (text.isNotBlank()) extractElements(id, text); ChangeBus.ping() }
            return@withContext id
        }
        if (sendAt != null) scheduleMessageInternal(convoId, text, sendAt, groupModeOverride, evidence, threadRoute)
        else queueComposeCarrier(convoId, text, attachments, groupModeOverride, evidence, threadRoute)
    }

    /** Accept into the durable queue only with a usable default and a pinned line. */
    suspend fun sendText(convoId: Long, text: String, groupModeOverride: Int? = null): Long? =
        withContext(Dispatchers.IO) { queueText(convoId, text, groupModeOverride) }

    private class StaleAutoReply : RuntimeException()

    private suspend fun queueText(
        convoId: Long, text: String, groupModeOverride: Int?,
        requiredLine: Int? = null, exactRecipient: String? = null, explainBlocked: Boolean = true,
        forwardTarget: ConversationEntity? = null, evidence: ForwardWriteEvidence? = null,
        autoReplyFresh: (() -> Boolean)? = null, autoReplyAdmission: (suspend () -> Boolean)? = null,
        autoReplyPermit: AutoReplyPermit? = null, carrierOnly: Boolean = false,
        threadRoute: ThreadSendRoute? = null,
    ): Long? {
        outgoingRecovery.await()
        val convo = db.conversations().byId(convoId)?.withSendMode(groupModeOverride) ?: return null
        if (!convo.matchesForwardTarget(forwardTarget) || !convo.matchesThreadRoute(threadRoute)) return null
        // The notes chat never uses a radio or requires an active SIM.
        if (NotesChat.isNotes(convo)) {
            if (carrierOnly || autoReplyAdmission != null) return null
            return if (evidence == null) saveNote(convoId, text)
                else saveForwardNote(convoId, text, emptyList(), evidence)
        }
        if (text.isBlank()) return null
        val line = chooseOutgoingLine(requiredLine, explainBlocked) ?: return null
        val addresses = exactRecipient?.let { listOf(it) } ?: sendTargets(convo, line)
        if (addresses.isEmpty() || (autoReplyPermit?.blocked != true &&
            !allowOutgoingOrExplain(convo, addresses, line, explainBlocked))) return null

        // A blocked automatic reply is an ordinary SMS, never an MMS or group send.
        val asGroupMms = if (autoReplyPermit?.blocked == true) false else textUsesMms(text, addresses, convo, line)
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
            isMine = true, status = MsgStatus.SENDING, isMms = asGroupMms, subId = line,
            dispatchMode = convo.groupMode, recipientStatuses = initialStatuses,
            automatedReply = autoReplyPermit != null, blockedAutoReply = autoReplyPermit?.blocked == true
        )
        suspend fun insertOutbox(): Long {
            if (autoReplyFresh?.invoke() == false) throw StaleAutoReply()
            evidence?.started = true
            // Arming can perform a blocking disk write. A stale arm remains a
            // source fence, but must never gain an outbox row or consume quota.
            if (autoReplyFresh?.invoke() == false) throw StaleAutoReply()
            return db.messages().insert(msg)
        }
        val id = try {
            chatFilterMutex.withLock {
                val accepted = db.withTransaction {
                    val current = db.conversations().byId(convoId)?.withSendMode(groupModeOverride) ?: return@withTransaction null
                    if (!current.matchesForwardTarget(forwardTarget) || !current.matchesThreadRoute(threadRoute) ||
                        (autoReplyPermit?.blocked != true && !allowOutgoingOrExplain(current, addresses, line, explainBlocked)) ||
                        (autoReplyAdmission != null && !autoReplyAdmission())) return@withTransaction null
                    val inserted = insertOutbox()
                    if (autoReplyFresh?.invoke() == false) throw StaleAutoReply()
                    if (autoReplyPermit?.blocked != true) db.conversations().unarchiveForNewMessage(inserted)
                    inserted
                }
                autoReplyPermits.entries.removeAll { !it.value.fresh() }
                if (accepted != null && autoReplyPermit != null && autoReplyPermits.size < 256)
                    autoReplyPermits[accepted] = autoReplyPermit
                accepted
            }
        } catch (_: StaleAutoReply) {
            return null
        } ?: return null
        evidence?.acceptedId = id
        messageCommitted(convoId)
        if (autoReplyPermit != null) {
            try {
                // The bounded wake/receiver lifetime must own actual carrier
                // handoff, not just the creation of a detached coroutine.
                if (asGroupMms) Sender.sendMmsAwaitHandoff(context, id, text, addresses, emptyList())
                else Sender.sendSmsAwaitHandoff(context, id, text, addresses)
            } catch (e: CancellationException) {
                withContext(kotlinx.coroutines.NonCancellable) {
                    chatFilterMutex.withLock { autoReplyPermits.remove(id) }
                    // PREPARED is interrupted; crossed handoff is unconfirmed.
                    // Neither can ever automatically retry this outgoing row.
                    recoverOutgoingMessage(id)
                }
                throw e
            }
        } else if (asGroupMms) {
            Sender.sendMms(context, id, text, addresses, emptyList())
        } else {
            Sender.sendSmsToAll(context, id, text, addresses)
        }
        scope.launch { extractElements(id, text); ChangeBus.ping() }
        return id
    }

    /** Send an MMS with one or more attachments (single recipient or group-MMS). */
    suspend fun sendAttachment(
        convoId: Long, text: String, attachments: List<Triple<String, String, String>>,
        groupModeOverride: Int? = null
    ): Long? = withContext(Dispatchers.IO) { queueAttachment(convoId, text, attachments, groupModeOverride) }

    private suspend fun queueAttachment(
        convoId: Long, text: String, attachments: List<Triple<String, String, String>>, groupModeOverride: Int?,
        forwardTarget: ConversationEntity? = null, evidence: ForwardWriteEvidence? = null,
        carrierOnly: Boolean = false, threadRoute: ThreadSendRoute? = null,
    ): Long? {
        outgoingRecovery.await()
        val convo = db.conversations().byId(convoId)?.withSendMode(groupModeOverride) ?: return null
        if (!convo.matchesForwardTarget(forwardTarget) || !convo.matchesThreadRoute(threadRoute)) return null
        if (NotesChat.isNotes(convo)) {
            if (carrierOnly) return null
            return if (evidence == null) saveNote(convoId, text, attachments)
                else saveForwardNote(convoId, text, attachments, evidence)
        }
        if (attachments.isEmpty()) return null
        val line = chooseOutgoingLine() ?: return null
        val addresses = sendTargets(convo, line)
        if (addresses.isEmpty() || !allowOutgoingOrExplain(convo, addresses, line)) return null
        val headroom = com.shomer.messages.util.VideoCompressor.targetBytes(context, line)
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
                    try {
                        r.setDataSource(path)
                        val ms = r.extractMetadata(
                            android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                        )?.toLongOrNull() ?: 0L
                        ms / 1000 > com.shomer.messages.util.VideoCompressor.maxDurationSec(headroom)
                    } finally {
                        r.release()
                    }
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
            isMms = true, dispatchMode = convo.groupMode, subId = line,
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
        val (id, partIds) = chatFilterMutex.withLock {
            attachmentStorageMutex.withLock {
                db.withTransaction {
                    val current = db.conversations().byId(convoId)?.withSendMode(groupModeOverride) ?: return@withTransaction null
                    if (!current.matchesForwardTarget(forwardTarget) || !current.matchesThreadRoute(threadRoute) ||
                        !allowOutgoingOrExplain(current, addresses, line)) return@withTransaction null
                    evidence?.started = true
                    val messageId = db.messages().insert(msg)
                    val partIds = preparedParts.map { db.parts().insert(it.copy(messageId = messageId)) }
                    db.conversations().unarchiveForNewMessage(messageId)
                    messageId to partIds
                }
            }
        } ?: return null
        evidence?.acceptedId = id
        messageCommitted(convoId)
        // The durable queue owns these files now. Opening another screen must
        // not cancel the prepared send after the draft was accepted.
        scope.launch {
            // videos over the carrier ceiling go through the compression
            // engine; a failed compression keeps the original path so nothing
            // that used to send can break (engine logs every step)
            val prepared = try {
                com.shomer.messages.sms.OutboundMediaBudget.prepare {
                    attachments.map { a ->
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
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (failure: Exception) {
                recoverOutgoingMessage(id)
                return@launch
            } catch (failure: OutOfMemoryError) {
                recoverOutgoingMessage(id)
                return@launch
            }
            val staged = prepared.toMutableList()
            val temporaryOutputs = prepared.zip(attachments).mapNotNull { (new, old) ->
                new.first.takeIf { it != old.first }
            }
            var committed = false
            try {
                if (needsCompress) {
                    committed = attachmentStorageMutex.withLock {
                        // Keep a durable, narrowly scoped marker before dropping the DB
                        // reference. A restart between the swap and cleanup is recoverable.
                        attachments.forEachIndexed { i, old ->
                            if (staged[i].first != old.first && !recordCompressionCleanup(old.first)) {
                                File(staged[i].first).delete()
                                staged[i] = old
                            }
                        }
                        db.withTransaction {
                            val pending = db.messages().byId(id)
                            if (pending?.status != MsgStatus.COMPRESSING || pending.deletedAt != null) {
                                return@withTransaction false
                            }
                            attachments.forEachIndexed { i, old ->
                                val (path, mime, name) = staged[i]
                                if (path != old.first) {
                                    check(db.parts().replaceCompressedFile(partIds[i], id, old.first, path,
                                        mime, name, File(path).length()) == 1)
                                }
                            }
                            check(db.messages().finishCompression(id) == 1)
                            true
                        }
                    }
                    if (!committed) return@launch
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // No platform handoff has happened yet. Show the accepted item
                // as interrupted instead of leaving it stuck as Compressing.
                recoverOutgoingMessage(id)
                return@launch
            } finally {
                if (!committed) temporaryOutputs.forEach { File(it).delete() }
            }
            // Send only the content represented by the committed queue rows.
            try {
                Sender.sendMms(context, id, text, addresses, staged)
            } finally {
                if (needsCompress) requestCompressionCleanup()
                scope.launch { if (text.isNotBlank()) extractElements(id, text); ChangeBus.ping() }
            }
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
        scope.launch {
            outgoingRecovery.await()
            cleanCompressionSources()
        }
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
            val states = dispatchStates(dao.forMessage(id), m.dispatchToken)
            val status = when {
                m.dispatchToken == "legacy" || (active.isEmpty() && m.dispatchToken.isNotEmpty()) ->
                    MsgStatus.SEND_UNCONFIRMED
                m.dispatchToken.isEmpty() || rows.isEmpty() -> MsgStatus.SEND_INTERRUPTED
                else -> DispatchPolicy.aggregate(states.values)
            }
            if (db.messages().finishOutgoingRecovery(id, m.dispatchToken, status,
                    withDispatchStatuses(m, states, missingStatus = status)) == 0) null else m.convoId
        } ?: return
        // A shade reply can await recovery while holding the visibility lock.
        // Retention must not re-enter that lock from the recovery barrier.
        refreshConversation(recovered, allowTrim = false)
        ChangeBus.ping()
    }

    /** The same policy lock serializes settings with the *actual* carrier
     * call. A positive DB claim is not an open-ended transport authorization. */
    internal suspend fun dispatchHandoff(messageId: Long, target: String, token: String,
                                        actual: List<String>, text: String, transport: () -> Unit): Boolean =
        chatFilterMutex.withLock {
            var autoAction: AutoReply.Decision? = null
            var autoFresh: (() -> Boolean)? = null
            val claimed = db.withTransaction {
                val m = db.messages().byId(messageId) ?: return@withTransaction false
                val c = db.conversations().byId(m.convoId) ?: return@withTransaction false
                val frozen = m.address.split("|").filter(String::isNotBlank)
                val receiverOk = if (target.isEmpty()) PhoneUtils.convoKey(actual) == PhoneUtils.convoKey(frozen)
                    else actual.size == 1 && PhoneUtils.normalize(actual.single()) == PhoneUtils.normalize(target) &&
                        frozen.any { PhoneUtils.normalize(it) == PhoneUtils.normalize(target) }
                if (m.deletedAt != null || m.status != MsgStatus.SENDING || m.dispatchToken != token ||
                    !Sender.canUseSubscription(context, m.subId) || !receiverOk || m.body != text
                ) return@withTransaction false
                val permit = autoReplyPermits[m.id]
                val allowed = !m.policyRevoked && if (m.automatedReply)
                    permit != null && exactAutoReplyAllowed(m, c, permit)
                else outgoingAllowed(c, frozen, m.subId)
                if (!allowed) {
                    db.messages().markPolicyRevoked(m.id)
                    autoReplyPermits.remove(m.id)
                    return@withTransaction false
                }
                val handoff = db.dispatches().startHandoff(messageId, target, token) == 1
                if (handoff) {
                    val consumed = autoReplyPermits.remove(m.id) // single recipient, one use
                    autoAction = consumed?.action
                    autoFresh = consumed?.fresh
                }
                handoff
            }
            if (!claimed || autoFresh?.invoke() == false) return@withLock false
            // Once/rotation are consumed only after a durable carrier-boundary
            // claim. A failed or interrupted local queue still retains its
            // source fence but does not pretend it reached the carrier.
            autoAction?.let { action ->
                if (!AutoReply.recordAccepted(Prefs.get(context), action)) {
                    com.shomer.messages.util.DiagLog.log(context, "auto-reply",
                        "carrier handoff claimed; quota write unconfirmed")
                }
            }
            // Preference commits can block; never start the carrier call once
            // this exact automatic source's elapsed deadline has expired.
            if (autoFresh?.invoke() == false) return@withLock false
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            scope.launch {
                // A missing framework callback never authorizes resubmission.
                kotlinx.coroutines.delay(120_000)
                onDispatchResult(messageId, target, token, 0, false, confirmationTimedOut = true)
            }
            transport()
            true
        }

    private fun dispatchStatus(row: OutgoingDispatch): Int =
        DispatchPolicy.dispatchStatus(row.sent, row.delivered, row.handoffState)

    private fun dispatchStates(rows: List<OutgoingDispatch>, activeToken: String): Map<String, Int> =
        DispatchPolicy.targetStates(activeToken, rows.map {
            DispatchPolicy.TargetState(it.target, it.token, dispatchStatus(it))
        })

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

    /** No carrier call while holding the SMS insert gate; only native mirror
     * registration. The MMS gate similarly prevents ingesting an in-flight mirror. */
    internal suspend fun <T> withOutgoingSmsProviderWrite(block: suspend () -> T): T = smsInsertMutex.withLock { block() }
    internal suspend fun <T> withOutgoingMmsProviderWrite(block: suspend () -> T): T = mmsIngestMutex.withLock { block() }

    /** Claim once before creating any provider rows or handing the send to Android. */
    internal suspend fun beginDispatch(messageId: Long, targets: List<String>, mms: Boolean): String? {
        outgoingRecovery.await()
        var interrupted: Long? = null
        val result = chatFilterMutex.withLock {
            db.withTransaction {
                val m = db.messages().byId(messageId) ?: return@withTransaction null
                val c = db.conversations().byId(m.convoId) ?: return@withTransaction null
                if (m.status != MsgStatus.SENDING || m.deletedAt != null || m.dispatchToken.isNotEmpty() ||
                    targets.isEmpty()) return@withTransaction null
                val permit = autoReplyPermits[m.id]
                if (m.policyRevoked || (if (m.automatedReply) permit == null || !exactAutoReplyAllowed(m, c, permit)
                    else !outgoingAllowed(c, m.address.split("|"), m.subId))) {
                    db.messages().markPolicyRevoked(m.id)
                    db.messages().finishOutgoingRecovery(m.id, m.dispatchToken, MsgStatus.SEND_INTERRUPTED, m.recipientStatuses)
                    autoReplyPermits.remove(m.id)
                    interrupted = m.convoId
                    return@withTransaction null
                }
                val token = java.util.UUID.randomUUID().toString()
                if (db.messages().claimDispatch(messageId, token) == 0) return@withTransaction null
                for (target in targets.distinct()) {
                    db.dispatches().put(OutgoingDispatch(messageId, target, token, mms,
                        DispatchPolicy.pending(1), DispatchPolicy.pending(1)))
                }
                token
            }
        }
        interrupted?.let { scope.launch { refreshAndPing(it) } }
        return result
    }

    internal suspend fun registerDispatch(
        messageId: Long, target: String, token: String, partCount: Int,
        providerId: Long?, providerDate: Long? = null, stagedFile: String? = null
    ): Boolean {
        val isMms = db.dispatches().find(messageId, target, token)?.isMms ?: return false
        val snapshot = providerId?.let { ProviderMessageIdentity.read(context, isMms, it) }
            ?.takeIf { it.canDelete && !it.isIncoming && (providerDate == null || it.cells["date"]?.toLongOrNull() == providerDate) }
        if (providerId != null && snapshot == null) return false
        return db.withTransaction {
            val row = db.dispatches().find(messageId, target, token) ?: return@withTransaction false
            val m = db.messages().byId(messageId) ?: return@withTransaction false
            if (row.handoffState != DispatchPolicy.PREPARED) return@withTransaction false
            if (row.providerId != null && (row.providerId != snapshot?.id ||
                    row.providerFingerprint != snapshot?.fingerprint)) return@withTransaction false
            if (m.deletedAt != null || m.dispatchToken != token || m.status != MsgStatus.SENDING) {
                // The mirror was already created, but its durable send owner
                // was revoked before handoff. Retain exact native proof for
                // the bin/retention path without restoring send authority.
                if (snapshot != null && row.providerId == null) db.dispatches().put(row.copy(
                    providerId = snapshot.id, providerDate = providerDate,
                    providerFingerprint = snapshot.fingerprint
                ))
                return@withTransaction false
            }
            db.dispatches().put(row.copy(
                sent = DispatchPolicy.pending(partCount), delivered = DispatchPolicy.pending(partCount),
                providerId = snapshot?.id, providerDate = providerDate, stagedFile = stagedFile,
                providerFingerprint = snapshot?.fingerprint
            ))
            if (snapshot != null && m.telephonyId == null) {
                db.messages().linkProvider(messageId, snapshot.id, row.isMms, snapshot.fingerprint)
            }
            true
        }
    }

    internal suspend fun lookupDispatch(messageId: Long, target: String, token: String): OutgoingDispatch? =
        db.dispatches().find(messageId, target, token)

    /** One transactional reducer for radio/carrier callbacks: part/attempt identity
     * cannot be confused with another send, and fan-out results cannot overwrite each other. */
    internal suspend fun onDispatchResult(
        messageId: Long, target: String, token: String, part: Int, ok: Boolean,
        delivery: Boolean = false, dispatchFailed: Boolean = false, submissionUnknown: Boolean = false,
        confirmationTimedOut: Boolean = false
    ) {
        val result = db.withTransaction {
            val m = db.messages().byId(messageId) ?: return@withTransaction null
            if (m.deletedAt != null || m.status == MsgStatus.CANCELED) return@withTransaction null
            val row = db.dispatches().find(messageId, target, token) ?: return@withTransaction null
            if (!submissionUnknown && !dispatchFailed && !confirmationTimedOut &&
                row.handoffState == DispatchPolicy.PREPARED
            ) return@withTransaction null
            val updated = when {
                confirmationTimedOut -> {
                    if (m.dispatchToken != token) return@withTransaction null
                    row.copy(handoffState = DispatchPolicy.afterCallbackTimeout(row.sent, row.handoffState))
                }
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
            // Empty token between claimRetry and beginDispatch is an actual queued retry.
            // An old result must not make the claim unstartable. While another attempt is
            // active, fold historical evidence without letting it replace an active target.
            if (DispatchPolicy.canProjectCallback(m.dispatchToken, m.status)) {
                val states = dispatchStates(rows, m.dispatchToken)
                if (m.recipientStatuses.isNotBlank()) {
                    db.messages().setRecipientStatuses(messageId, withDispatchStatuses(m, states))
                }
                val projected = DispatchPolicy.aggregate(states.values)
                // Trash can revoke a claimed fan-out while one recipient's
                // framework outcome remains unknown. Later partial callbacks
                // must not reopen the next recipient's handoff gate.
                val status = if (m.status == MsgStatus.SEND_UNCONFIRMED && projected == MsgStatus.SENDING)
                    m.status else DispatchPolicy.nextQueueStatus(m.status, projected)
                if (m.status != MsgStatus.READ_BY_RECIPIENT &&
                    (m.status != MsgStatus.DELIVERED || status == MsgStatus.READ_BY_RECIPIENT)) {
                    db.messages().setStatus(messageId, status)
                }
            }
            m.convoId to updated
        } ?: return

        val row = result.second
        if (!row.isMms && row.providerId != null) {
            val next = dispatchStatus(row)
            if (next != MsgStatus.SENDING && next != MsgStatus.SEND_UNCONFIRMED) {
                val box = if (next == MsgStatus.FAILED) Telephony.Sms.MESSAGE_TYPE_FAILED
                    else Telephony.Sms.MESSAGE_TYPE_SENT
                runCatching {
                    val native = ProviderMessageIdentity.read(context, false, row.providerId)
                        ?.takeIf { it.matchesVerified(row.providerFingerprint, expectedMine = true) }
                        ?: return@runCatching
                    val (guard, args) = native.guard()
                    context.contentResolver.update(
                        ProviderMessageIdentity.uri(false, native.id),
                        ContentValues(1).apply { put(Telephony.Sms.TYPE, box) }, guard, args
                    )
                }
            }
        }
        messageCommitted(result.first)
    }

    /** Exact durable copy ownership remains valid beyond the bounded legacy
     * preferences map. Only verified positive MMS Sent evidence reconciles a
     * crossed handoff; an outbox/failed/unknown native row never authorizes retry. */
    internal suspend fun reconcileOutgoingProvider(snapshot: ProviderMessageIdentity.Snapshot): Boolean {
        if (snapshot.isIncoming || !snapshot.canDelete) return false
        val copies = db.dispatches().byProvider(snapshot.isMms, snapshot.id, snapshot.fingerprint)
        if (copies.isEmpty()) return false
        val exact = copies.singleOrNull() ?: return true // ambiguous ownership: suppress import, not status mutation
        if (exact.isMms && exact.sent == "." && exact.handoffState != DispatchPolicy.PREPARED &&
            snapshot.cells["msg_box"] == Telephony.Mms.MESSAGE_BOX_SENT.toString()) {
            val fresh = ProviderMessageIdentity.read(context, true, snapshot.id)
            if (fresh?.matchesVerified(exact.providerFingerprint, expectedMine = true) == true &&
                fresh.cells["msg_box"] == Telephony.Mms.MESSAGE_BOX_SENT.toString()) {
                onDispatchResult(exact.messageId, exact.target, exact.token, 0, true)
            }
        }
        return true
    }

    /** Box moved in the system store (outbox -> sent/failed): reflect it on a
     *  linked outgoing row. Upgrade-only rules. */
    private suspend fun applyBoxHeal(existing: MessageEntity, boxNow: Int) {
        // A provider read happened outside this transaction. Re-read the queue
        // and reject legacy healing if a retry has since become authoritative.
        val mapped = when (boxNow) {
            Telephony.Mms.MESSAGE_BOX_SENT -> MsgStatus.SENT
            5 -> MsgStatus.FAILED
            else -> return
        }
        val changed = db.withTransaction {
            val current = db.messages().byId(existing.id) ?: return@withTransaction false
            if (current.deletedAt != null ||
                (current.dispatchToken.isNotEmpty() && current.dispatchToken != "legacy") ||
                db.dispatches().forMessage(current.id).isNotEmpty() ||
                current.telephonyId == null || current.telephonyId != existing.telephonyId ||
                current.telephonyIsMms != existing.telephonyIsMms)
                return@withTransaction false
            if ((mapped == MsgStatus.SENT && current.status in listOf(MsgStatus.SENDING, MsgStatus.FAILED)) ||
                (mapped == MsgStatus.FAILED && current.status == MsgStatus.SENDING)) {
                db.messages().setStatus(current.id, mapped)
                true
            } else false
        }
        if (changed) refreshAndPing(existing.convoId)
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
                        if (d.first > 0 && d.second > 0) db.parts().backfillDims(
                            part.id, part.messageId, part.filePath, part.size, part.mimeType, d.first, d.second
                        )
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

    private val nativeReadMutex = Mutex()

    /** Only newly viewed rows, and only their exact local→provider identities. */
    internal suspend fun markExactIncomingRead(convoId: Long, ids: List<Long>): Int {
        if (ids.isEmpty()) return 0
        val (changed, native) = db.withTransaction {
            var count = 0
            val targets = ArrayList<NativeReadTarget>()
            ids.distinct().chunked(400).forEach { batch ->
                val pending = db.messages().exactNativeReadTargets(convoId, batch)
                val updated = db.messages().markExactRead(convoId, batch)
                if (updated > 0) targets.addAll(pending)
                count += updated
            }
            count to targets
        }
        postNativeRead(native)
        return changed
    }

    internal suspend fun markIncomingThreadRead(convoId: Long, fromShade: Boolean = false) {
        val native = db.withTransaction {
            val pending = db.messages().nativeReadTargets(convoId, shade = fromShade)
            db.messages().markVisibleThreadRead(convoId)
            pending
        }
        postNativeRead(native, fromShade)
    }

    internal suspend fun markIncomingShadeSummaryRead() {
        val native = db.withTransaction {
            val pending = db.messages().nativeReadTargets(convoId = null, shade = true)
            db.messages().markNotificationUnreadRead()
            pending
        }
        postNativeRead(native, fromShade = true)
    }

    /** This is a local attention flag; do not clear native SEEN or re-alert the phone. */
    internal suspend fun markNewestLocallyUnread(convoId: Long) = nativeReadMutex.withLock {
        db.messages().markNewestVisibleIncomingUnread(convoId)
    }

    private fun postNativeRead(rows: List<NativeReadTarget>, fromShade: Boolean = false) {
        if (rows.isEmpty()) return
        scope.launch {
            for (target in rows) {
                ensureActive()
                if (!NativeReadProjection.canWrite(context)) break
                try {
                    nativeReadMutex.withLock {
                        val current = db.messages().byId(target.id) ?: return@withLock
                        if (!target.stillRead(current)) return@withLock
                        if (fromShade) {
                            val convo = db.conversations().byId(target.convoId) ?: return@withLock
                            if (convo.hidden || convo.notifBlocked || (convo.filtered && !current.filterPass)) return@withLock
                        }
                        NativeReadProjection.mark(context, target)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Provider reconciliation is best-effort; never undo the local action.
                }
            }
        }
    }

    suspend fun sendPendingReadRecs(convoId: Long, exactVisibleIds: Collection<Long>) = withContext(Dispatchers.IO) {
        if (exactVisibleIds.isEmpty() || !Prefs.get(context).respondReadReports) return@withContext
        val since = System.currentTimeMillis() - 7 * 24 * 3600_000L
        for (ids in exactVisibleIds.asSequence().filter { it > 0 }.distinct().chunked(100)) {
            for (m in db.messages().readReceiptCandidates(convoId, ids, since)) {
                if (MmsStub.isStub(m.body)) continue
                val c = db.conversations().byId(convoId) ?: continue
                if (!outgoingAllowed(c, listOf(m.address), m.subId)) continue
                try {
                    com.shomer.messages.sms.MmsReadReceipts.submit(context, m, ::isNumberBlocked) {
                        db.messages().readReceiptCandidates(convoId, listOf(m.id), since)
                            .singleOrNull()?.let { current ->
                                current.telephonyId == m.telephonyId && current.subId == m.subId &&
                                    current.address == m.address && current.providerFingerprint == m.providerFingerprint &&
                                    !MmsStub.isStub(current.body) &&
                                    db.conversations().byId(convoId)?.let {
                                        outgoingAllowed(it, listOf(current.address), current.subId)
                                    } == true
                            } == true
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    com.shomer.messages.util.DiagLog.log(context, "mms-delivery",
                        "eligible read receipt could not submit: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private suspend fun redeemableMmsPart(part: PartEntity, allowInBin: Boolean = false): Pair<File, Uri>? {
        val parent = db.messages().byId(part.messageId) ?: return null
        val mms = parent.telephonyId?.takeIf { it > 0 } ?: return null
        if (parent.isMine || !parent.isMms || !parent.telephonyIsMms || (!allowInBin && parent.deletedAt != null)) return null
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

    // Serializes clearing a cache copy, using it, and removing its provider backup.
    // Separate from the ingress mutex: ingestion itself can soft-delete a duplicate.
    private val attachmentStorageMutex = Mutex()

    private fun compressionCleanupDir() = File(context.filesDir, "replaced_compression_sources")

    // Only direct, nonsymlink child paths in the app attachment store are
    // eligible. A marker is a filename, never an arbitrary path to delete.
    private fun recordCompressionCleanup(path: String): Boolean = runCatching {
        val file = File(path)
        val attachmentDir = File(context.filesDir, "parts").absoluteFile
        val root = attachmentDir.canonicalFile
        if (file.absoluteFile != File(attachmentDir, file.name) || file.canonicalFile != File(root, file.name)) {
            return@runCatching false
        }
        val dir = compressionCleanupDir()
        if (!dir.isDirectory && !dir.mkdirs()) return@runCatching false
        val marker = File(dir, file.name)
        marker.createNewFile() || marker.isFile
    }.getOrDefault(false)

    // Called both after the swap and after a composer clears its successful
    // draft. Either order is safe; startup also takes care of interrupted cleanup.
    internal fun requestCompressionCleanup() {
        scope.launch { cleanCompressionSources() }
    }

    private suspend fun cleanCompressionSources() {
        try {
            attachmentStorageMutex.withLock {
                val dir = File(context.filesDir, "parts").absoluteFile
                val root = dir.canonicalFile
                val prefs = Prefs.get(context)
                for (marker in compressionCleanupDir().listFiles().orEmpty()) {
                    val file = File(dir, marker.name)
                    val canonical = file.canonicalFile
                    if (!marker.isFile || canonical != File(root, file.name)) continue
                    val deleted = db.withTransaction {
                        if (db.parts().countByPath(file.path) != 0 ||
                            (canonical != file && db.parts().countByPath(canonical.path) != 0)) {
                            return@withTransaction false
                        }
                        prefs.ifNoDraftPartReference(file.path) {
                            prefs.ifNoDraftPartReference(canonical.path) {
                                com.shomer.messages.ui.PrivateComposeAdmissionStore.journal(context)
                                    .ifUnownedPart(file.name) { !file.exists() || file.delete() }
                            }
                        }
                    }
                    if (deleted) marker.delete()
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // Cleanup is best-effort; keep the marker and never block a carrier send.
        }
    }

    /** Only evict exact copies which can be rebuilt from the device's MMS store. */
    suspend fun clearMmsCache() = withContext(Dispatchers.IO) {
        var after = 0L
        while (true) {
            val batch = db.parts().incomingCachePage(after)
            if (batch.isEmpty()) break
            for (part in batch) {
                after = part.id
                attachmentStorageMutex.withLock {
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

    /** A stale draft editor must not unlink another draft, journal or a committed part. */
    internal fun releaseDraftParts(paths: List<String>) {
        if (paths.isEmpty()) return
        scope.launch {
            val prefs = Prefs.get(context)
            val journal = com.shomer.messages.ui.PrivateComposeAdmissionStore.journal(context)
            attachmentStorageMutex.withLock {
                for (path in paths.distinct()) {
                    val file = com.shomer.messages.ui.ComposeAttachments.ownedPart(context, path) ?: continue
                    if (db.parts().countByPath(path) != 0 || db.parts().countByPath(file.path) != 0) continue
                    prefs.ifNoDraftPartReference(path) {
                        prefs.ifNoDraftPartReference(file.path) {
                            journal.ifUnownedPart(file.name) { file.delete() }
                        }
                    }
                }
            }
        }
    }

    /** Only app-owned files with their complete, expected content may be used. */
    private fun localAttachment(part: PartEntity): File? {
        val root = File(context.filesDir, "parts").canonicalFile
        val file = File(part.filePath).canonicalFile
        return file.takeIf {
            it.path.startsWith(root.path + File.separator) && it.isFile &&
                it.length() > 0 && (part.size <= 0L || it.length() == part.size)
        }
    }

    /** Caller owns attachmentStorageMutex. Replace a missing or truncated
     * cache file only after a complete verified provider copy was staged. */
    private suspend fun restoreAttachmentLocked(part: PartEntity): File? {
        localAttachment(part)?.let { return it }
        if (part.size !in 1..IncomingMmsCache.MAX_BYTES) return null
        var pending: File? = null
        try {
            val (file, source) = redeemableMmsPart(part, allowInBin = true) ?: return null
            if (db.parts().countByPath(part.filePath) != 1) return null
            file.parentFile?.mkdirs()
            val temp = File.createTempFile(".mms-copy-", ".pending", file.parentFile)
            pending = temp
            val copied = context.contentResolver.openInputStream(source)?.use { input ->
                temp.outputStream().use { output ->
                    IncomingMmsCache.copyExact(input, output, part.size)
                }
            } == true
            if (copied && temp.renameTo(file)) return localAttachment(part)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // A provider part that cannot be read is not a successful recovery.
        } finally {
            pending?.delete()
        }
        return null
    }

    /** Recreate missing copies on demand without a carrier/network request. */
    suspend fun restoreIncomingMmsCopies(parts: List<PartEntity>): Boolean = withContext(Dispatchers.IO) {
        attachmentStorageMutex.withLock {
            var restored = false
            for (part in parts) {
                if (localAttachment(part) == null && restoreAttachmentLocked(part) != null) restored = true
            }
            restored
        }
    }

    /** Stream original bytes or fail. Clearing cache cannot remove the file
     * between recovery and use. Never substitutes a thumbnail or empty body. */
    internal suspend fun writeCompleteAttachment(part: PartEntity, output: java.io.OutputStream): Long =
        withContext(Dispatchers.IO) {
            attachmentStorageMutex.withLock {
                val file = restoreAttachmentLocked(part) ?: throw MissingMessageAttachment()
                val size = file.length()
                file.inputStream().use { input ->
                    if (!AttachmentCompleteness.copyExact(input, output, size)) throw MissingMessageAttachment()
                }
                size
            }
        }

    internal suspend fun haveCompleteAttachments(parts: List<PartEntity>): Boolean = withContext(Dispatchers.IO) {
        attachmentStorageMutex.withLock { parts.all { restoreAttachmentLocked(it) != null } }
    }

    suspend fun enforceAutoDelete(keep: Int) = withContext(Dispatchers.IO) {
        if (keep < 1) return@withContext
        for (c in db.conversations().visible()) {
            if (NotesChat.isNotes(c)) continue
            if (trimCompletedHistory(c.id, keep)) refreshConversation(c.id, allowTrim = false)
        }
        ChangeBus.ping()
    }

    /** Called only after the exact provider notification is removed. */
    internal suspend fun removeDownloadedMmsStub(mmsId: Long, fingerprint: String) = mmsIngestMutex.withLock {
        val stub = db.messages().providerCandidates(mmsId, true)
            .singleOrNull { it.providerFingerprint == fingerprint } ?: return@withLock
        if (MmsStub.isStub(stub.body)) {
            com.shomer.messages.notify.NotificationHelper.deleteMessageContent(context) { withdraw ->
                val current = db.messages().byId(stub.id)?.takeIf {
                    it.providerFingerprint == fingerprint && MmsStub.isStub(it.body)
                }
                if (current != null) {
                    db.messages().hardDelete(current.id)
                    withdraw(current)
                }
            }
            refreshAndPing(stub.convoId)
        }
    }

    /** Ingest a notification-ind as a tappable download stub when there is
     *  no active automatic download, and notify like any incoming message. */
    internal suspend fun publishIncomingMmsState(mmsId: Long, expectedFingerprint: String, state: Int) = withContext(Dispatchers.IO) {
        val snapshot = ProviderMessageIdentity.read(context, true, mmsId) ?: return@withContext
        if (snapshot.cells["m_type"] != "130" || !snapshot.isIncoming ||
            snapshot.fingerprint != expectedFingerprint) return@withContext
        if (db.messages().setMmsTransferState(mmsId, snapshot.fingerprint, MmsStub.pendingBody(), state) != 0)
            ChangeBus.ping()
    }

    suspend fun ingestNotificationStub(mmsId: Long, notify: Boolean = true) = withContext(Dispatchers.IO) {
        var dateMs = System.currentTimeMillis()
        try {
            context.contentResolver.query(
                Uri.parse("content://mms"), arrayOf("date"),
                "_id = ?", arrayOf(mmsId.toString()), null
            )?.use { c -> if (c.moveToFirst()) dateMs = c.getLong(0) * 1000L }
        } catch (_: Exception) {}
        val result = ingestMms(mmsId, dateMs, Telephony.Mms.MESSAGE_BOX_INBOX, forceStub = true) ?: return@withContext
        val (msg, convo) = result
        if (notify && !msg.isMine && !msg.blockedByKeyword) {
            com.shomer.messages.notify.NotificationHelper
                .notifyMessage(context, convo, msg)
        }
    }

    /** Public entry for MmsPushReceiver: apply a persisted read/delivery
     *  indication (matches the 0.9.50 behavior the engine gave us for free). */
    suspend fun applyMmsIndication(indId: Long, mType: Int) = handleMmsIndication(indId, mType)

    private suspend fun handleMmsIndication(indId: Long, mType: Int) = withContext(Dispatchers.IO) {
        if (mType !in intArrayOf(134, 136)) return@withContext
        val resolver = context.contentResolver
        val indication = ProviderMessageIdentity.read(context, true, indId) ?: return@withContext
        val mid = indication.carrierId ?: return@withContext
        if (!indication.isIncoming || indication.line < 0 ||
            indication.cells["m_type"]?.toIntOrNull() != mType) return@withContext
        val isRead = mType == 136
        val actualStatus = runCatching {
            resolver.query(ProviderMessageIdentity.uri(true, indId),
                arrayOf("read", if (isRead) Telephony.Mms.READ_STATUS else "st"), null, null, null
            )?.use { if (it.moveToFirst() && it.getInt(0) == 0 && !it.isNull(1)) it.getInt(1) else null }
        }.getOrNull() ?: return@withContext
        // A ReadOrigInd can explicitly say deleted without reading; a delivery
        // forward is not proof the intended recipient retrieved the content.
        if (actualStatus != if (isRead) 128 else 129) return@withContext
        val recipientType = if (isRead) 137 else 151
        val recipient = runCatching {
            resolver.query(Uri.parse("content://mms/$indId/addr"), arrayOf("address"), "type = ?",
                arrayOf(recipientType.toString()), null)?.use { c ->
                buildSet {
                    while (c.moveToNext()) c.getString(0)?.takeIf { it.isNotBlank() && it != "insert-address-token" }
                        ?.let { add(PhoneUtils.normalize(it)) }
                }.singleOrNull()
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@withContext

        val sentId = runCatching {
            resolver.query(Telephony.Mms.CONTENT_URI, arrayOf("_id"),
                "m_id = ? AND sub_id = ? AND msg_box = ? AND m_type = 128",
                arrayOf(mid, indication.line.toString(), Telephony.Mms.MESSAGE_BOX_SENT.toString()), null
            )?.use { if (it.moveToFirst()) it.getLong(0).takeIf { _ -> !it.moveToNext() } else null }
        }.getOrNull() ?: return@withContext
        val sent = ProviderMessageIdentity.read(context, true, sentId)?.takeIf {
            MmsSentDispatchProof.verifiedSent(it, mid, indication.line)
        } ?: return@withContext
        val initialProof = resolveSentDispatch(sent, recipient)
        val message = when (initialProof) {
            is MmsSentDispatchProof.Result.Exact -> db.messages().byId(initialProof.attempt.messageId)
            MmsSentDispatchProof.Result.NoLedger -> linkedProviderRow(sent)?.takeIf {
                sent.matchesVerified(it.providerFingerprint, expectedMine = true)
            } ?: com.shomer.messages.util.BroadcastCopies.messageIdFor(context, sent)?.let { db.messages().byId(it) }
            MmsSentDispatchProof.Result.Refused -> null
        } ?: return@withContext
        // The box/type/filter query is not an immutable identity. Confirm the
        // exact native row again before entering a short Room-only transaction.
        val freshSent = ProviderMessageIdentity.read(context, true, sentId)?.takeIf {
            MmsSentDispatchProof.verifiedSent(it, mid, indication.line) && it.fingerprint == sent.fingerprint
        } ?: return@withContext

        val changed = db.withTransaction {
            val current = db.messages().byId(message.id) ?: return@withTransaction false
            if (!current.isMine || current.deletedAt != null ||
                current.status !in listOf(MsgStatus.SENDING, MsgStatus.SENT, MsgStatus.DELIVERED, MsgStatus.READ_BY_RECIPIENT))
                return@withTransaction false
            val targets = current.address.split('|').map(PhoneUtils::normalize).filter(String::isNotBlank).distinct()
            if (recipient !in targets) return@withTransaction false
            val currentProof = resolveSentDispatch(freshSent, recipient)
            when (initialProof) {
                is MmsSentDispatchProof.Result.Exact -> {
                    val exact = (currentProof as? MmsSentDispatchProof.Result.Exact)?.attempt
                        ?: return@withTransaction false
                    if (exact.messageId != current.id || !MmsSentDispatchProof.sameAttempt(initialProof.attempt, exact) ||
                        !MmsSentDispatchProof.ownsCurrent(exact, current.dispatchToken)) return@withTransaction false
                }
                MmsSentDispatchProof.Result.NoLedger -> {
                    // A legacy claim must not override a newly recorded or
                    // ambiguous modern owner. Re-read any prior attempts too.
                    if (currentProof != MmsSentDispatchProof.Result.NoLedger ||
                        db.dispatches().forMessage(current.id).isNotEmpty()) return@withTransaction false
                }
                MmsSentDispatchProof.Result.Refused -> return@withTransaction false
            }
            val mayUpdateQueue = current.status != MsgStatus.SENDING
            if (targets.size == 1) {
                if (!mayUpdateQueue) return@withTransaction false
                if (isRead) db.messages().setStatus(current.id, MsgStatus.READ_BY_RECIPIENT)
                else if (current.status != MsgStatus.READ_BY_RECIPIENT) db.messages().setStatus(current.id, MsgStatus.DELIVERED)
                return@withTransaction true
            }
            val marks = current.recipientStatuses.split(',').filter { it.contains('=') }
                .associate { it.substringBefore('=') to it.substringAfter('=') }.toMutableMap()
            if (isRead) marks[recipient] = "R"
            else if (marks[recipient] !in setOf("R", MsgStatus.READ_BY_RECIPIENT.toString())) marks[recipient] = "D"
            db.messages().setRecipientStatuses(current.id, marks.entries.joinToString(",") { "${it.key}=${it.value}" })
            val values = targets.map { marks[it] }
            val readValues = setOf("R", MsgStatus.READ_BY_RECIPIENT.toString())
            val deliveredValues = readValues + setOf("D", MsgStatus.DELIVERED.toString())
            if (mayUpdateQueue && values.all { it in readValues })
                db.messages().setStatus(current.id, MsgStatus.READ_BY_RECIPIENT)
            else if (mayUpdateQueue && values.all { it in deliveredValues } && current.status != MsgStatus.READ_BY_RECIPIENT)
                db.messages().setStatus(current.id, MsgStatus.DELIVERED)
            true
        }
        if (changed) {
            val (where, args) = indication.guard()
            runCatching {
                resolver.update(ProviderMessageIdentity.uri(true, indId),
                    ContentValues().apply { put("read", 1) }, where, args)
            }
            messageCommitted(message.convoId)
        }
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

    suspend fun cancelAutomaticRetry(messageId: Long): Boolean {
        val m = db.messages().byId(messageId) ?: return false
        if (db.messages().cancelAutomaticRetry(messageId) == 0) return false
        refreshAndPing(m.convoId)
        return true
    }

    suspend fun armAutomaticRetry(messageId: Long): Boolean {
        val updated = chatFilterMutex.withLock { db.withTransaction {
            val m = db.messages().byId(messageId) ?: return@withTransaction null
            val c = db.conversations().byId(m.convoId) ?: return@withTransaction null
            if (!m.isMine || m.deletedAt != null || m.status != MsgStatus.FAILED || m.automatedReply ||
                m.policyRevoked || !outgoingAllowed(c, m.address.split("|"), m.subId) ||
                !Sender.canUseSubscription(context, m.subId) ||
                db.dispatches().forMessage(m.id).any { dispatchStatus(it) == MsgStatus.SEND_UNCONFIRMED }
            ) return@withTransaction null
            db.messages().setStatus(messageId, MsgStatus.RETRYING)
            m
        } } ?: return false
        refreshAndPing(updated.convoId)
        return true
    }

    suspend fun retry(messageId: Long, automatic: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        outgoingRecovery.await()
        val queued = chatFilterMutex.withLock { db.withTransaction {
            val m = db.messages().byId(messageId) ?: return@withTransaction null
            if (!m.isMine || m.deletedAt != null ||
                (automatic && m.status != MsgStatus.RETRYING) ||
                m.status !in listOf(MsgStatus.FAILED, MsgStatus.CANCELED, MsgStatus.RETRYING, MsgStatus.SEND_INTERRUPTED)
            ) {
                return@withTransaction null
            }
            val convo = db.conversations().byId(m.convoId) ?: return@withTransaction null
            if (NotesChat.isNotes(convo) || chooseOutgoingLine(m.subId, explain = !automatic) == null ||
                (automatic && !Sender.hasServiceOnSubscription(context, m.subId))
            ) return@withTransaction null
            // Existing wire recipients win over mutable group membership. For a
            // broadcast, resend only recipients with a known failed attempt.
            val original = m.address.split("|").filter { it.isNotBlank() }.ifEmpty { sendTargets(convo, m.subId) }
            if (m.automatedReply || (automatic && m.policyRevoked) ||
                !allowOutgoingOrExplain(convo, original, m.subId, !automatic)) {
                if (automatic) {
                    db.messages().markPolicyRevoked(m.id)
                    db.messages().cancelAutomaticRetry(m.id)
                }
                return@withTransaction null
            }
            val attempts = db.dispatches().forMessage(m.id)
            val prior = parseStatuses(m.recipientStatuses)
            val states = dispatchStates(attempts, m.dispatchToken)
            if (states.containsValue(MsgStatus.SEND_UNCONFIRMED)) return@withTransaction null
            val broadcast = original.size > 1 && if (attempts.isEmpty()) {
                (m.dispatchMode.takeIf { it >= 0 } ?: convo.groupMode) == GroupMode.BROADCAST
            } else attempts.all { it.target.isNotEmpty() }
            val unsuccessful = if (broadcast && attempts.isNotEmpty()) {
                val failed = states.filterValues { it == MsgStatus.FAILED }
                    .keys.map(PhoneUtils::normalize).toSet()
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
            if (!automatic) db.messages().clearPolicyRevoked(m.id)
            db.messages().clearTelephonyId(m.id)
            Triple(m, unsuccessful, db.parts().byMessage(m.id))
        } } ?: return@withContext false
        val (m, targets, parts) = queued
        if (m.isMms || parts.isNotEmpty()) {
            Sender.sendMms(context, m.id, m.body, targets,
                parts.map { Triple(it.filePath, it.mimeType, it.fileName) })
        } else {
            Sender.sendSmsToAll(context, m.id, m.body, targets)
        }
        refreshAndPing(m.convoId)
        true
    }

    // ---- scheduled ----

    /** store a note in the notes chat (local only, already read). */
    suspend fun saveNote(
        convoId: Long, text: String, attachments: List<Triple<String, String, String>> = emptyList()
    ): Long? = withContext(Dispatchers.IO) {
        val id = NotesChat.save(context, db, convoId, text, attachments) ?: return@withContext null
        if (text.isNotBlank()) extractElements(id, text)
        refreshAndPing(convoId)
        id
    }

    private suspend fun saveForwardNote(
        convoId: Long, text: String, attachments: List<Triple<String, String, String>>,
        evidence: ForwardWriteEvidence,
    ): Long? {
        val id = NotesChat.save(context, db, convoId, text, attachments, forwardEvidence = evidence)
            ?: return null
        scope.launch {
            if (text.isNotBlank()) extractElements(id, text)
            refreshAndPing(convoId)
        }
        return id
    }

    private val scheduleWriteMutex = Mutex()

    suspend fun scheduleMessage(
        convoId: Long, text: String, sendAt: Long, groupModeOverride: Int? = null
    ): Long? = scheduleMessageInternal(convoId, text, sendAt, groupModeOverride, evidence = null)

    private suspend fun scheduleMessageInternal(
        convoId: Long, text: String, sendAt: Long, groupModeOverride: Int?, evidence: LocalAdmissionEvidence?,
        threadRoute: ThreadSendRoute? = null,
    ): Long? = withContext(Dispatchers.IO) {
        val convo = db.conversations().byId(convoId)?.withSendMode(groupModeOverride) ?: return@withContext null
        if (!convo.matchesThreadRoute(threadRoute)) return@withContext null
        if (NotesChat.isNotes(convo)) {
            // A change in destination after Compose's preflight must never enter the old note path.
            return@withContext if (evidence == null) saveNote(convoId, text) else null
        }
        if (text.isBlank() || sendAt <= System.currentTimeMillis()) return@withContext null
        val line = chooseOutgoingLine() ?: return@withContext null
        val addresses = sendTargets(convo, line)
        if (addresses.isEmpty() || !allowOutgoingOrExplain(convo, addresses, line)) return@withContext null
        val msg = MessageEntity(
            convoId = convoId, address = addresses.joinToString("|"), body = text, date = sendAt,
            isMine = true, status = MsgStatus.SCHEDULED, scheduledAt = sendAt, subId = line,
            isMms = textUsesMms(text, addresses, convo, line), dispatchMode = convo.groupMode
        )
        // Return acceptance only when the alarm and its durable row both exist.
        // A DB read by an alarm fired during the transaction waits for the commit.
        val id = scheduleWriteMutex.withLock {
            // Complete the accepted write across lifecycle cancellation. Serialize
            // rollback cleanup against any later insert that could reuse the ID.
            withContext(kotlinx.coroutines.NonCancellable) {
                var armedId: Long? = null
                try {
                    val committed = chatFilterMutex.withLock { db.withTransaction {
                        val current = db.conversations().byId(convoId)?.withSendMode(groupModeOverride) ?: return@withTransaction null
                        if (sendAt <= System.currentTimeMillis() || !current.matchesThreadRoute(threadRoute) ||
                            !allowOutgoingOrExplain(current, addresses, line))
                            return@withTransaction null
                        evidence?.started = true
                        val inserted = db.messages().insert(msg)
                        armedId = inserted
                        setAlarm(inserted, sendAt)
                        inserted
                    } }
                    // Only after the required alarm was registered and Room committed.
                    evidence?.acceptedId = committed
                    if (committed != null) messageCommitted(convoId)
                    committed
                } catch (e: Exception) {
                    armedId?.let { runCatching { cancelAlarm(it) } }
                    throw e
                }
            }
        } ?: return@withContext null
        // The postcommit summary owns preview/retention; failure is not failure to schedule.
        id
    }

    suspend fun cancelScheduled(messageId: Long) {
        val m = db.withTransaction {
            val row = db.messages().byId(messageId) ?: return@withTransaction null
            if (db.messages().deleteScheduled(messageId) == 0) return@withTransaction null
            db.elements().deleteByMessage(messageId)
            row
        } ?: return
        runCatching { cancelAlarm(messageId) }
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
        var blockedConvo: Long? = null
        var earlyAlarmAt: Long? = null
        val scheduled = chatFilterMutex.withLock { db.withTransaction {
            val m = db.messages().byId(messageId) ?: return@withTransaction null
            val at = m.scheduledAt ?: return@withTransaction null
            val now = System.currentTimeMillis()
            val earliest = ScheduledDelivery.earliestAutomatic(now)
            if (m.status != MsgStatus.SCHEDULED && !(sendNow && MsgStatus.isPendingSchedule(m.status))) {
                return@withTransaction null
            }
            if (!sendNow) when (ScheduledDelivery.decision(at, now)) {
                ScheduledDelivery.Decision.WAIT -> {
                    earlyAlarmAt = at
                    return@withTransaction null
                }
                ScheduledDelivery.Decision.HOLD -> {
                    if (db.messages().holdMissedSchedule(messageId, earliest) == 1) blockedConvo = m.convoId
                    return@withTransaction null
                }
                ScheduledDelivery.Decision.SEND -> Unit
            }
            val convo = db.conversations().byId(m.convoId) ?: return@withTransaction null
            if (NotesChat.isNotes(convo)) return@withTransaction null
            val addresses = m.address.split("|").filter { it.isNotBlank() }
            if (addresses.isEmpty()) return@withTransaction null
            val permitted = !m.policyRevoked && allowOutgoingOrExplain(convo, addresses, m.subId, sendNow)
            val canSend = permitted && chooseOutgoingLine(m.subId, explain = sendNow) != null
            // The SIM/role checks can block: a clock move can now make this
            // broadcast early again, or put it past the late-send cutoff.
            val claimTime = System.currentTimeMillis()
            val claimEarliest = ScheduledDelivery.earliestAutomatic(claimTime)
            if (!sendNow) when (ScheduledDelivery.decision(at, claimTime)) {
                ScheduledDelivery.Decision.WAIT -> {
                    earlyAlarmAt = at
                    return@withTransaction null
                }
                ScheduledDelivery.Decision.HOLD -> {
                    if (db.messages().holdMissedSchedule(messageId, claimEarliest) == 1) blockedConvo = m.convoId
                    return@withTransaction null
                }
                ScheduledDelivery.Decision.SEND -> Unit
            }
            if (!canSend) {
                if (!permitted) {
                    db.messages().markPolicyRevoked(messageId)
                    if (db.messages().interruptDueSchedule(messageId, Long.MAX_VALUE) == 1) blockedConvo = m.convoId
                    return@withTransaction null
                }
                // Due alarms never wait to surprise-send on a different line or
                // after role regain. An early explicit Send now can leave it armed.
                if (at <= claimTime && db.messages().interruptDueSchedule(messageId, claimTime) == 1)
                    blockedConvo = m.convoId
                return@withTransaction null
            }
            // Mode, recipients, line and SMS/MMS choice were frozen when accepted.
            val asMms = m.isMms
            if (db.messages().claimScheduled(messageId, claimTime, addresses.joinToString("|"), asMms, sendNow, claimEarliest) == 0) {
                return@withTransaction null
            }
            if (convo.isGroup) {
                db.messages().setRecipientStatuses(messageId,
                    addresses.joinToString(",") { "${PhoneUtils.normalize(it)}=${MsgStatus.SENDING}" })
            }
            db.conversations().unarchiveForNewMessage(messageId)
            Triple(m, addresses, asMms)
        } } ?: run {
            // The old one-shot alarm was consumed. Arm its exact still-pending row
            // outside the claim transaction, in the normal alarm-write lock order.
            earlyAlarmAt?.let { rearmPendingAlarm(messageId, it) }
            blockedConvo?.let { cancelAlarm(messageId); refreshAndPing(it) }
            return
        }
        val (m, addresses, asMms) = scheduled
        // The durable claim already makes any stale broadcast inert.
        runCatching { cancelAlarm(messageId) }
        if (asMms) Sender.sendMms(context, messageId, m.body, addresses, emptyList())
        else Sender.sendSmsToAll(context, messageId, m.body, addresses)
        extractElements(messageId, m.body)
        refreshAndPing(m.convoId)
    }

    fun rescheduleAllAlarms() { scope.launch { rearmSchedules(futureOnly = false) } }

    /** A permission grant only upgrades still-future alarms; never sends past items. */
    internal suspend fun rescheduleFutureAlarms() = rearmSchedules(futureOnly = true)

    private suspend fun rearmSchedules(futureOnly: Boolean) {
        ScheduledDelivery.eachIsolated(db.messages().scheduled(), onFailure = { _, e ->
            com.shomer.messages.util.DiagLog.log(context, "schedule", "rearm failed: ${e.javaClass.simpleName}")
        }) { m ->
            val at = m.scheduledAt ?: return@eachIsolated
            val now = System.currentTimeMillis()
            if (at <= now) {
                // The same clock and SQL cutoff used by a real alarm applies here.
                if (!futureOnly) fireScheduled(m.id)
            } else {
                rearmPendingAlarm(m.id, at, strictlyFuture = futureOnly)
            }
        }
    }

    private suspend fun rearmPendingAlarm(messageId: Long, at: Long, strictlyFuture: Boolean = false) {
        val changed = scheduleWriteMutex.withLock {
            db.withTransaction {
                val live = db.messages().byId(messageId) ?: return@withTransaction false
                if (live.status != MsgStatus.SCHEDULED || !live.isMine || live.deletedAt != null ||
                    live.scheduledAt != at || (strictlyFuture && at <= System.currentTimeMillis())
                ) return@withTransaction false
                try {
                    // If the clock moved forward again before re-registration, a new
                    // broadcast will still have to pass the normal due/late claim checks.
                    setAlarm(messageId, at)
                    false
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val failed = db.messages().markScheduleAlarmFailed(messageId, at) == 1
                    runCatching { cancelAlarm(messageId) }
                    com.shomer.messages.util.DiagLog.log(context, "schedule",
                        "alarm could not be registered: ${e.javaClass.simpleName}")
                    failed
                }
            }
        }
        if (changed) ChangeBus.ping()
    }

    enum class ScheduleAlarmRetry { REGISTERED, PAST_DUE, UNAVAILABLE }

    /** Only an explicit request can rearm a failed registration. It never sends a message. */
    suspend fun retryScheduleAlarm(messageId: Long): ScheduleAlarmRetry = withContext(Dispatchers.IO) {
        val result = scheduleWriteMutex.withLock {
            withContext(kotlinx.coroutines.NonCancellable) {
                var armed = false
                try {
                    db.withTransaction {
                        val row = db.messages().byId(messageId) ?: return@withTransaction ScheduleAlarmRetry.UNAVAILABLE
                        val c = db.conversations().byId(row.convoId) ?: return@withTransaction ScheduleAlarmRetry.UNAVAILABLE
                        if (row.policyRevoked || !outgoingAllowed(c, row.address.split("|"), row.subId))
                            return@withTransaction ScheduleAlarmRetry.UNAVAILABLE
                        val at = row.scheduledAt ?: return@withTransaction ScheduleAlarmRetry.UNAVAILABLE
                        val now = System.currentTimeMillis()
                        if (at <= now) {
                            return@withTransaction if (db.messages().holdUnarmedSchedule(messageId, at, now) == 1)
                                ScheduleAlarmRetry.PAST_DUE else ScheduleAlarmRetry.UNAVAILABLE
                        }
                        if (db.messages().restoreScheduleAlarm(messageId, at, now) != 1) {
                            return@withTransaction ScheduleAlarmRetry.UNAVAILABLE
                        }
                        armed = true
                        setAlarm(messageId, at)
                        ScheduleAlarmRetry.REGISTERED
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (armed) runCatching { cancelAlarm(messageId) }
                    com.shomer.messages.util.DiagLog.log(context, "schedule",
                        "manual alarm registration failed: ${e.javaClass.simpleName}")
                    ScheduleAlarmRetry.UNAVAILABLE
                }
            }
        }
        if (result != ScheduleAlarmRetry.UNAVAILABLE) ChangeBus.ping()
        result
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

    /** Delete every exact native mirror, including historical retry and fan-out
     * copies. A partial failure keeps the local ledger available for repair. */
    private suspend fun deleteFromTelephony(m: MessageEntity, allowDelete: Boolean = true): Boolean {
        val proofs = NativeCopyDeletion.proofs(m, db.dispatches().forMessage(m.id))
        return NativeCopyDeletion.complete(proofs, expectedMine = m.isMine, allowDelete = allowDelete,
            read = { locator -> ProviderMessageIdentity.readForImport(context, locator.isMms, locator.id) },
            delete = { native ->
                val (where, args) = native.guard()
                context.contentResolver.delete(ProviderMessageIdentity.uri(native.isMms, native.id), where, args) == 1
            },
            onUnverified = { native ->
                // Preserve the existing legacy suppression behavior, but never
                // suppress or delete a reused locator that does not match.
                if (m.providerFingerprint == null && native.id == m.telephonyId &&
                    native.isMms == m.telephonyIsMms && linkedProviderRow(native)?.id == m.id)
                    com.shomer.messages.util.BroadcastCopies.suppress(context, native)
            },
            onOwnedFailure = { native -> com.shomer.messages.util.BroadcastCopies.suppress(context, native) },
        )
    }

    private enum class LocalDelete { COMPLETE, PHONE_COPY_KEPT, ATTACHMENT_MISSING }

    private suspend fun softDeleteWithAttachments(message: MessageEntity, now: Long, removeProvider: Boolean): LocalDelete =
        withContext(Dispatchers.IO) {
            com.shomer.messages.notify.NotificationHelper.deleteMessageContent(context) { withdraw ->
                attachmentStorageMutex.withLock {
                    val m = db.messages().byId(message.id) ?: return@withLock LocalDelete.COMPLETE
                    if (m.deletedAt != null) return@withLock LocalDelete.COMPLETE
                    if (!db.parts().byMessage(m.id).all { restoreAttachmentLocked(it) != null }) {
                        return@withLock LocalDelete.ATTACHMENT_MISSING
                    }
                    // Revoke dispatch before withdrawing the exact shade preview.
                    if (db.messages().softDelete(m.id, now) == 0) return@withLock LocalDelete.COMPLETE
                    withdraw(m)
                    if (MsgStatus.isPendingSchedule(m.status)) runCatching { cancelAlarm(m.id) }
                    if (removeProvider && !deleteFromTelephony(m)) LocalDelete.PHONE_COPY_KEPT else LocalDelete.COMPLETE
                }
            }
        }

    private fun reportAttachmentOperationFailed(stringId: Int) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            com.shomer.messages.ui.DsmsToast.makeText(context, stringId, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    suspend fun deleteMessage(messageId: Long): Boolean {
        val m = db.messages().byId(messageId) ?: return true
        when (softDeleteWithAttachments(m, System.currentTimeMillis(), removeProvider = !m.locked)) {
            LocalDelete.ATTACHMENT_MISSING -> {
                reportAttachmentOperationFailed(com.shomer.messages.R.string.delete_missing_attachment)
                return false
            }
            LocalDelete.PHONE_COPY_KEPT -> reportAttachmentOperationFailed(com.shomer.messages.R.string.delete_phone_copy_kept)
            LocalDelete.COMPLETE -> Unit
        }
        refreshAndPing(m.convoId)
        return true
    }

    /** Recover missing phone-store messages without replacing app-owned history.
     * An interrupted repair can leave additional rows, never an empty inbox. */
    suspend fun repairChats(onProgress: (Int) -> Unit) = syncMutex.withLock {
        // No outer Room transaction here: incoming processing can hold the
        // per-format mutexes while awaiting a DB write. Repair adds one row at
        // a time under the same mutexes, then refreshes summaries without trim.
        importFromTelephonyInner(onProgress, onSteps = null, repairOnly = true).requireComplete()
    }

    /** Mute a conversation. Muting and blocking are mutually exclusive — set
     *  one and the other clears, so the menu never shows a stale "unmute" next
     *  to an active block. */
    suspend fun setMuted(convoId: Long, muted: Boolean) {
        com.shomer.messages.notify.NotificationHelper.changeVisibility(context, convoId) {
            db.conversations().setMuted(convoId, muted)
            if (muted) db.conversations().setNotifBlocked(convoId, false)
        }
        com.shomer.messages.notify.NotificationHelper.refreshConvoChannels(context, convoId)
        ChangeBus.ping()
    }

    suspend fun setNotifBlocked(convoId: Long, blocked: Boolean) {
        com.shomer.messages.notify.NotificationHelper.changeVisibility(context, convoId) {
            db.conversations().setNotifBlocked(convoId, blocked)
            if (blocked) db.conversations().setMuted(convoId, false)
        }
        com.shomer.messages.notify.NotificationHelper.refreshConvoChannels(context, convoId)
        ChangeBus.ping()
    }

    suspend fun setConvoHidden(convoId: Long, hidden: Boolean) {
        com.shomer.messages.notify.NotificationHelper.changeVisibility(context, convoId) {
            db.conversations().setHidden(convoId, hidden)
        }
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

    suspend fun deleteMessages(ids: Collection<Long>, includeLocked: Boolean): Boolean {
        val changed = LinkedHashSet<Long>()
        var complete = true
        var phoneCopyKept = false
        val now = System.currentTimeMillis()
        for (id in ids) {
            val m = db.messages().byId(id) ?: continue
            if (m.locked && !includeLocked) continue
            when (softDeleteWithAttachments(m, now, removeProvider = true)) {
                LocalDelete.COMPLETE -> changed.add(m.convoId)
                LocalDelete.PHONE_COPY_KEPT -> {
                    changed.add(m.convoId)
                    phoneCopyKept = true
                }
                LocalDelete.ATTACHMENT_MISSING -> complete = false
            }
        }
        for (id in changed) refreshAndPing(id)
        if (!complete) reportAttachmentOperationFailed(com.shomer.messages.R.string.delete_missing_attachment)
        if (phoneCopyKept) reportAttachmentOperationFailed(com.shomer.messages.R.string.delete_phone_copy_kept)
        return complete
    }

    private val draftPreviewMutex = Mutex()

    internal suspend fun refreshDraftPreview(convoId: Long) = draftPreviewMutex.withLock {
        val latest = Prefs.get(context).storedDraft(convoId)
        val preview = latest.text.ifBlank {
            com.shomer.messages.ui.DraftPrompt.decode(latest.attachments).firstOrNull()?.third.orEmpty()
        }
        db.conversations().setDraft(convoId, preview)
    }

    suspend fun deleteThread(convoId: Long, includeLocked: Boolean): Boolean {
        val victims = db.messages().threadMessagesForDelete(convoId, if (includeLocked) 1 else 0)
        val complete = deleteMessages(victims.map { it.id }, includeLocked)
        if (complete) draftPreviewMutex.withLock {
            Prefs.get(context).invalidateDraft(convoId)
            db.conversations().setDraft(convoId, "")
        }
        refreshAndPing(convoId)
        return complete
    }

    suspend fun restoreMessage(messageId: Long, expectedDeletedAt: Long? = null): Boolean = withContext(Dispatchers.IO) {
        val changedConvo = attachmentStorageMutex.withLock {
            val m = db.messages().byId(messageId) ?: return@withLock null
            val deletedAt = m.deletedAt ?: return@withLock null
            if (expectedDeletedAt != null && deletedAt != expectedDeletedAt) return@withLock null
            if (!db.parts().byMessage(messageId).all { restoreAttachmentLocked(it) != null }) {
                reportAttachmentOperationFailed(com.shomer.messages.R.string.restore_missing_attachment)
                return@withLock null
            }
            if (db.messages().restore(messageId, deletedAt) == 0) return@withLock null
            if (MsgStatus.isPendingSchedule(m.status)) runCatching { cancelAlarm(messageId) }
            m.telephonyId?.let { id ->
                val row = ProviderMessageIdentity.read(context, m.telephonyIsMms, id)
                if (row != null && linkedProviderRow(row)?.id == m.id)
                    com.shomer.messages.util.BroadcastCopies.unsuppress(context, row)
            }
            m.convoId
        } ?: return@withContext false
        refreshAndPing(changedConvo)
        true
    }

    suspend fun hardDeleteMessage(
        messageId: Long,
        allowTrim: Boolean = true,
        expiredBefore: Long? = null,
        expectedDeletedAt: Long? = null
    ) =
        withContext(Dispatchers.IO) {
            var phoneCopyKept = false
            val m = attachmentStorageMutex.withLock {
                val removed = db.withTransaction {
                    val row = db.messages().byId(messageId) ?: return@withTransaction null
                    // Manual Empty Bin and startup cleanup both start from lists
                    // that can become stale while the user restores another row.
                    val deletedAt = row.deletedAt ?: return@withTransaction null
                    if (expectedDeletedAt != null && deletedAt != expectedDeletedAt) return@withTransaction null
                    if (expiredBefore != null && deletedAt >= expiredBefore) return@withTransaction null
                    if (row.isMine && db.dispatches().forMessage(row.id).any { it.providerId != null } &&
                        !deleteFromTelephony(row, allowDelete = expiredBefore == null)) {
                        // A cascading hard delete would erase the only exact
                        // provider-copy proofs. Keep this bin row for repair.
                        phoneCopyKept = true
                        return@withTransaction null
                    }
                    val owned = db.parts().byMessage(messageId)
                    db.parts().deleteByMessage(messageId)
                    db.elements().deleteByMessage(messageId)
                    db.messages().hardDelete(messageId)
                    row to owned
                } ?: return@withLock null
                discardUnreferencedRetentionParts(removed.second, Prefs.get(context))
                removed.first
            }
            if (phoneCopyKept && expiredBefore == null)
                reportAttachmentOperationFailed(com.shomer.messages.R.string.delete_phone_copy_kept)
            m?.let {
                if (allowTrim) refreshAndPing(it.convoId) else {
                    refreshConversation(it.convoId, allowTrim = false)
                    ChangeBus.ping()
                }
            }
            Unit
        }

    /** Auto-empty: does NOT respect locks (lock is already cleared when a message enters the bin). */
    private val binCleanupRunning = java.util.concurrent.atomic.AtomicBoolean()
    fun cleanRecycleBin() {
        if (!binCleanupRunning.compareAndSet(false, true)) return
        scope.launch {
          try {
            val prefs = Prefs.get(context)
            val days = prefs.binRetentionDays
            if (days <= 0) return@launch
            val cutoff = System.currentTimeMillis() - days * 86_400_000L
            val messages = db.messages()
            val maxId = messages.retentionLatestId()
            var after = 0L
            while (prefs.binRetentionDays == days && !restoreInterlock.restoring) {
                val page = messages.expiredBinPage(cutoff, after, maxId, 32)
                if (page.isEmpty()) break
                for (id in page) {
                    if (prefs.binRetentionDays != days || restoreInterlock.restoring) break
                    restoreInterlock.retain(Unit) {
                        hardDeleteMessage(id, allowTrim = false, expiredBefore = cutoff)
                    }
                }
                after = page.last()
            }
          } finally { binCleanupRunning.set(false) }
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
            if (!ContactsHelper.hasPermission(context)) {
                if (prefs.chatFilterContacts) applyChatFilter()
                return@launch
            }
            val contacts = ContactsHelper.loadAllOrNull(context) ?: run {
                if (prefs.chatFilterContacts) applyChatFilter()
                return@launch
            }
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
            if (changed && prefs.chatFilterContacts) applyChatFilter()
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
        cancelled: () -> Boolean = { false },
        onSteps: ((phase: Int, done: Int, total: Int) -> Unit)? = null
    ): PhoneImportResult = syncMutex.withLock {
        runPhoneImport(onProgress, cancelled, onSteps)
    }

    internal suspend fun beginPhoneRestore(owner: Any) = restoreInterlock.begin(owner)

    internal fun finishPhoneRestore(owner: Any) {
        restoreInterlock.end(owner)
        // Content-observer callbacks suppressed during restore are represented by this catch-up.
        syncRecentFromTelephony()
    }

    internal suspend fun importForRestore(
        owner: Any,
        onSteps: ((phase: Int, done: Int, total: Int) -> Unit)? = null,
    ): PhoneImportResult {
        restoreInterlock.requireOwner(owner)
        return runPhoneImport({}, { false }, onSteps)
    }

    private suspend fun runPhoneImport(
        onProgress: (Int) -> Unit, cancelled: () -> Boolean,
        onSteps: ((phase: Int, done: Int, total: Int) -> Unit)?
    ): PhoneImportResult {
        bulkImporting = true
        try {
            return importFromTelephonyInner(onProgress, onSteps, cancelled = cancelled)
        } finally {
            bulkImporting = false
        }
    }

    /** True while the full import runs (per-chat contact lookups wait). */
    @Volatile
    private var bulkImporting = false

    private suspend fun importFromTelephonyInner(
        onProgress: (Int) -> Unit,
        onSteps: ((phase: Int, done: Int, total: Int) -> Unit)?,
        repairOnly: Boolean = false,
        cancelled: () -> Boolean = { false }
    ): PhoneImportResult = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        suspend fun checkCancelled() {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (cancelled()) throw CancellationException("Phone import cancelled")
        }
        checkCancelled()
        // learn this phone's own number(s) from sent MMS senders FIRST — without
        // this, sent and received group messages computed different conversation
        // keys and sent messages landed in a parallel copy of the group
        if (!repairOnly) try {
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
                checkCancelled()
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
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Number voting is optional; the actual scans are tracked below. */ }

        // Counting is only a progress estimate. A count error must not
        // prevent an independent scan of the other message store.
        fun estimate(uri: Uri, idColumn: String): Long = try {
            resolver.query(uri, arrayOf(idColumn), null, null, null)?.use { it.count.toLong() } ?: 0
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { 0 }

        val total = (estimate(Telephony.Sms.CONTENT_URI, Telephony.Sms._ID) +
            estimate(Telephony.Mms.CONTENT_URI, Telephony.Mms._ID)).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
        var done = 0
        fun step(stride: Int) {
            if (done < Int.MAX_VALUE) done++
            if (done % stride == 0) {
                onProgress((done * 100L / total).coerceAtMost(100).toInt())
                onSteps?.invoke(1, done, total)
            }
        }
        val smsComplete = scanPhoneStore {
            checkCancelled()
            val cursor = resolver.query(
                Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms._ID),
                null, null, "${Telephony.Sms.DATE} ASC"
            ) ?: error("Phone SMS store is unavailable")
            cursor.use { c ->
                while (c.moveToNext()) {
                    checkCancelled()
                    importProviderSms(c.getLong(0), repairOnly, liveSync = false)
                    step(50)
                }
            }
        }
        val mmsComplete = scanPhoneStore {
            checkCancelled()
            val cursor = resolver.query(
                Telephony.Mms.CONTENT_URI,
                arrayOf(Telephony.Mms._ID, Telephony.Mms.DATE, Telephony.Mms.MESSAGE_BOX),
                null, null, "${Telephony.Mms.DATE} ASC"
            ) ?: error("Phone MMS store is unavailable")
            cursor.use { c ->
                while (c.moveToNext()) {
                    checkCancelled()
                    ingestMms(c.getLong(0), c.getLong(1) * 1000L, c.getInt(2),
                        bulk = true, repairOnly = repairOnly)
                    step(20)
                }
            }
        }

        checkCancelled()
        onSteps?.invoke(1, done, total)
        val all = db.conversations().all()
        all.forEachIndexed { i, convo ->
            checkCancelled()
            refreshConversation(convo.id, allowTrim = false)
            if (i % 5 == 0 || i == all.size - 1) onSteps?.invoke(2, i + 1, all.size)
        }
        checkCancelled()
        onProgress(100)
        refreshContactNames(force = true)
        ChangeBus.ping()
        PhoneImportResult(smsComplete, mmsComplete)
    }

    /** Recover verified native rows the app missed; a timestamp is never a dedup key. */
    fun syncRecentFromTelephony() {
        if (restoreInterlock.restoring) return
        recentSyncWorker.start()
        recentSyncRequests.trySend(Unit)
    }

    private suspend fun importProviderSms(id: Long, repairOnly: Boolean, liveSync: Boolean): Long? =
        smsInsertMutex.withLock {
            val native = try {
                ProviderMessageIdentity.readSmsForImport(context, id)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!liveSync) throw e
                null
            } ?: return@withLock null
            val row = native.identity
            if ((!row.isIncoming && reconcileOutgoingProvider(row)) || linkedProviderRow(row) != null ||
                com.shomer.messages.util.BroadcastCopies.suppressed(context, row) ||
                com.shomer.messages.util.BroadcastCopies.messageIdFor(context, row) != null) return@withLock null
            val address = row.cells["address"]?.takeIf { it.isNotBlank() } ?: return@withLock null
            val body = row.cells["body"].orEmpty()
            val date = row.cells["date"]?.toLongOrNull() ?: return@withLock null
            val type = row.cells["type"]?.toIntOrNull() ?: return@withLock null
            if (type !in 1..6 || type == Telephony.Sms.MESSAGE_TYPE_DRAFT ||
                (repairOnly && !RepairImportPolicy.isCompletedSms(type))) return@withLock null
            val mine = !row.isIncoming
            // Give an app-created provider row enough time to register its
            // exact identity; foreign rows converge on the next reconciliation.
            if (liveSync && mine && System.currentTimeMillis() - date < 15_000L) return@withLock null
            if (!mine && isNumberBlocked(address)) return@withLock null
            val status = when (type) {
                Telephony.Sms.MESSAGE_TYPE_INBOX -> MsgStatus.RECEIVED
                Telephony.Sms.MESSAGE_TYPE_FAILED -> MsgStatus.FAILED
                Telephony.Sms.MESSAGE_TYPE_OUTBOX, Telephony.Sms.MESSAGE_TYPE_QUEUED ->
                    if (liveSync && System.currentTimeMillis() - date < 10 * 60_000L) MsgStatus.SENDING
                    else MsgStatus.FAILED
                else -> MsgStatus.SENT
            }
            val convo = getOrCreateConversation(listOf(address))
            val localId = chatFilterMutex.withLock {
                db.withTransaction {
                    val current = policy()
                    val liveConvo = refreshFilterFlags(db.conversations().byId(convo.id) ?: convo, current)
                    val keyword = !mine && matchesKeyword(body, address)
                    val code = if (!mine) incomingProjection(liveConvo, body, keyword, current) else ""
                    db.messages().insert(MessageEntity(
                        convoId = convo.id, address = address, body = body, date = date, isMine = mine,
                        status = status, read = native.read || mine, blockedByKeyword = keyword,
                        filterPass = code.isNotBlank(), filterCode = code,
                        subId = row.line, telephonyId = id, telephonyIsMms = false, providerFingerprint = row.fingerprint
                    ))
                }
            }
            if (liveSync) extractElements(localId, body)
            convo.id
        }

    /** Keyset pages keep provider cursors short-lived and never nest file/DB
     * ingestion inside an open cursor. Every pass still reconciles the entire
     * recent range, so late writes / missed notifications remain recoverable. */
    private suspend fun syncRecentPass() {
        val resolver = context.contentResolver
        val cutoff = System.currentTimeMillis() - 48 * 3600_000L
        val changed = LinkedHashSet<Long>()
        try {
            var after = -1L
            while (true) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val ids = ArrayList<Long>(128)
                resolver.query(Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms._ID),
                    "${Telephony.Sms.DATE} > ? AND ${Telephony.Sms._ID} > ?",
                    arrayOf(cutoff.toString(), after.toString()), "${Telephony.Sms._ID} ASC")?.use { c ->
                    while (ids.size < 128 && c.moveToNext()) {
                        val id = c.getLong(0)
                        check(id > (ids.lastOrNull() ?: after))
                        ids.add(id)
                    }
                }
                if (ids.isEmpty()) break
                after = ids.last()
                for (id in ids) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    importProviderSms(id, repairOnly = false, liveSync = true)?.let { convo ->
                        changed.add(convo)
                        messageCommitted(convo)
                    }
                }
                // Publish exact summaries; messageCommitted already queues independent retention.
                for (id in changed) refreshConversationSummary(id)
                changed.clear()
                kotlinx.coroutines.yield()
                if (ids.size < 128) break
            }
        } catch (e: CancellationException) { throw e }
          catch (_: Exception) { /* Next conflated/entry pass retries the recent range. */ }
        data class NativeMmsRow(val id: Long, val date: Long, val box: Int)
        try {
            var after = -1L
            while (true) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val page = ArrayList<NativeMmsRow>(64)
                resolver.query(Telephony.Mms.CONTENT_URI,
                    arrayOf(Telephony.Mms._ID, Telephony.Mms.DATE, Telephony.Mms.MESSAGE_BOX),
                    "${Telephony.Mms.DATE} > ? AND ${Telephony.Mms._ID} > ?",
                    arrayOf((cutoff / 1000).toString(), after.toString()), "${Telephony.Mms._ID} ASC")?.use { c ->
                    while (page.size < 64 && c.moveToNext()) {
                        val id = c.getLong(0)
                        check(id > (page.lastOrNull()?.id ?: after))
                        page.add(NativeMmsRow(id, c.getLong(1), c.getInt(2)))
                    }
                }
                if (page.isEmpty()) break
                after = page.last().id
                for (row in page) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    // Do not ingest a still-in-flight outgoing fan-out copy.
                    if (row.box != Telephony.Mms.MESSAGE_BOX_INBOX &&
                        System.currentTimeMillis() - row.date * 1000 < 15_000L) continue
                    ingestMms(row.id, row.date * 1000L, row.box)
                    if (row.box == Telephony.Mms.MESSAGE_BOX_INBOX &&
                        db.messages().hasDeferredMmsNotice(row.id) && finishIncomingMms(row.id))
                        MmsPushReceiver.finishLocalRecovery(context, row.id)
                }
                kotlinx.coroutines.yield()
                if (page.size < 64) break
            }
        } catch (e: CancellationException) { throw e }
          catch (_: Exception) { /* A subsequent pass retries exact physical rows. */ }
        ChangeBus.ping()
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
