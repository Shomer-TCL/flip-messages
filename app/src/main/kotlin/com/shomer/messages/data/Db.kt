package com.shomer.messages.data

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Embedded
import androidx.room.Fts4
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update

// ============================== Message status ==============================
object MsgStatus {
    const val RECEIVED = 0
    const val SENDING = 1
    const val SENT = 2
    const val DELIVERED = 3
    const val FAILED = 4
    const val CANCELED = 5
    const val SCHEDULED = 6
    /** the recipient's phone reported the MMS as read (read-orig-ind) */
    const val READ_BY_RECIPIENT = 7
    /** parked for auto-retry when service returns */
    const val RETRYING = 8
    /** video transcode in progress before the send */
    const val COMPRESSING = 9
    /** a "Note to self" — stored only, never sent, no status label */
    const val NOTE = 10
    const val SEND_UNCONFIRMED = 11
    const val SEND_INTERRUPTED = 12
    const val SCHEDULE_MISSED = 13
    const val SCHEDULE_ALARM_FAILED = 14

    fun isPendingSchedule(status: Int): Boolean =
        status == SCHEDULED || status == SCHEDULE_MISSED || status == SCHEDULE_ALARM_FAILED
}

// Bin entries are history, not authority to resume an old send. Apply this
// both when trashing and when restoring rows left by an older app version.
private const val REVOKE_BIN_SEND = "status = CASE WHEN isMine = 0 THEN status " +
    "WHEN status IN (6, 13, 14) THEN 5 WHEN status = 8 THEN 12 " +
    "WHEN status IN (1, 9) THEN CASE WHEN dispatchToken = '' THEN 12 ELSE 11 END " +
    "ELSE status END, scheduledAt = CASE WHEN isMine = 1 AND status IN (6, 13, 14) " +
    "THEN NULL ELSE scheduledAt END"

// Canonical visibility: an off-whitelist chat exposes ONLY an extracted
// verification token. Raw rows remain in storage for later permitted history.
private const val HAS_CODE = "EXISTS(SELECT 1 FROM messages p WHERE p.convoId = c.id " +
    "AND p.isMine = 0 AND p.filterPass = 1 AND p.filterCode != '' AND p.deletedAt IS NULL AND p.blockedByKeyword = 0)"
private const val UNFILTERED_CHAT = "(c.filtered = 0 OR (c.walled = 1 AND $HAS_CODE))"
private const val WALLED_CHATS = "SELECT w.id FROM conversations w WHERE w.walled = 1"
private const val CODE_PASS = "(isMine = 0 AND filterPass = 1 AND filterCode != '')"
private const val NOT_WALLED = "($CODE_PASS OR convoId NOT IN ($WALLED_CHATS))"
private const val NOT_WALLED_LIST = "m.convoId NOT IN ($WALLED_CHATS)"
private const val VISIBLE_THREAD_MESSAGE = "deletedAt IS NULL AND blockedByKeyword = 0 AND $NOT_WALLED"
private const val CODE_ONLY = "convoId IN ($WALLED_CHATS)"
// Explicit projection prevents accidental raw content use in a user-facing DAO.
// Transport identity remains usable for exact read/delete reconciliation, never
// attachment or original message body presentation.
private const val VISIBLE_MESSAGE_COLUMNS = "id, convoId, address," +
    "CASE WHEN $CODE_ONLY THEN filterCode ELSE body END AS body,date,isMine,status,read,locked,deletedAt," +
    "CASE WHEN $CODE_ONLY THEN 0 ELSE isMms END AS isMms,subId,scheduledAt,blockedByKeyword,recipientStatuses," +
    "CASE WHEN $CODE_ONLY THEN '' ELSE deliveryDebug END AS deliveryDebug,elementsExtracted,telephonyId,telephonyIsMms," +
    "dispatchToken,dispatchMode,incomingNoticeClaimed,providerFingerprint,inboundPduDigest," +
    "CASE WHEN $CODE_ONLY THEN 0 ELSE mmsIncomplete END AS mmsIncomplete,mmsNoticeMode,mmsExpectedParts,filterPass," +
    "CASE WHEN $CODE_ONLY THEN filterCode ELSE '' END AS filterCode,blockedAutoReply,policyRevoked,automatedReply," +
    "CASE WHEN $CODE_ONLY THEN 0 ELSE mmsTransferState END AS mmsTransferState"
private const val VISIBLE_PARTS = "SELECT p.* FROM parts p JOIN messages m ON p.messageId = m.id " +
    "WHERE m.convoId = :convoId AND m.deletedAt IS NULL AND m.blockedByKeyword = 0 " +
    "AND $NOT_WALLED_LIST"
private const val MEDIA_VISIBILITY = " FROM parts p JOIN messages m ON p.messageId = m.id " +
    "WHERE m.convoId = :convoId AND m.deletedAt IS NULL AND m.blockedByKeyword = 0 " +
    "AND $NOT_WALLED_LIST AND (p.mimeType LIKE 'image/%' OR p.mimeType LIKE 'video/%')"
private const val MEDIA_ROWS = "SELECT p.*,m.date AS mediaDate" + MEDIA_VISIBILITY
private const val MEDIA_NEWER = " AND (m.date > :date OR (m.date = :date AND p.id > :id))"
private const val MEDIA_OLDER = " AND (m.date < :date OR (m.date = :date AND p.id < :id))"
private const val VISIBLE_MEDIA = "SELECT p.*" + MEDIA_VISIBILITY +
    " ORDER BY m.date DESC, p.id DESC"
// A list entry may appear before its cached summary is refreshed. Never use
// the unfiltered summary/draft in a code-only chat.
private const val LATEST_CODE = "SELECT p.filterCode FROM messages p WHERE p.convoId = c.id " +
    "AND p.isMine=0 AND p.filterPass=1 AND p.filterCode!='' AND p.deletedAt IS NULL AND p.blockedByKeyword=0 ORDER BY p.date DESC,p.id DESC LIMIT 1"
private const val VISIBLE_CONVERSATION_COLUMNS =
    "c.id,c.convoKey,c.addresses,c.cachedNames,c.cachedPhotoUri,c.isGroup,c.groupMode,c.customName," +
    "CASE WHEN c.walled=1 THEN COALESCE(($LATEST_CODE),'') ELSE c.snippet END AS snippet," +
    "CASE WHEN c.walled=1 THEN COALESCE((SELECT p.date FROM messages p WHERE p.convoId=c.id AND p.isMine=0 " +
    "AND p.filterPass=1 AND p.filterCode!='' AND p.deletedAt IS NULL AND p.blockedByKeyword=0 ORDER BY p.date DESC,p.id DESC LIMIT 1),0) " +
    "ELSE c.snippetDate END AS snippetDate,CASE WHEN c.walled=1 THEN 0 ELSE c.snippetIsMine END AS snippetIsMine," +
    "CASE WHEN c.walled=1 THEN (SELECT COUNT(*) FROM messages p WHERE p.convoId=c.id AND p.isMine=0 AND p.filterPass=1 " +
    "AND p.filterCode!='' AND p.deletedAt IS NULL AND p.blockedByKeyword=0 AND p.read=0) ELSE c.unreadCount END AS unreadCount,c.pinned,c.archived,c.muted,c.notifBlocked,c.hidden," +
    "CASE WHEN c.walled=1 THEN '' ELSE c.draft END AS draft,c.customTone,c.vibrateMode,c.filtered,c.walled"
private const val RETENTION_HISTORY = "deletedAt IS NULL AND locked = 0 AND mmsIncomplete = 0 AND ((isMine = 0 AND read = 1) OR (isMine = 1 AND status IN (" +
    MsgStatus.SENT + ", " + MsgStatus.DELIVERED + ", " + MsgStatus.READ_BY_RECIPIENT + ")))"

data class RetentionKey(val id: Long, val date: Long)
data class InboxVisibility(val id: Long, val filtered: Boolean, val walled: Boolean)

object GroupMode {
    const val BROADCAST = 0
    const val GROUP_MMS = 1
}

object ElementType {
    const val PHONE = 0
    const val EMAIL = 1
    const val URL = 2
    const val ADDRESS = 3
}

// ============================== Entities ==============================

@Entity(tableName = "conversations", indices = [Index(value = ["convoKey"], unique = true)])
data class ConversationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    // stable identity: sorted normalized addresses joined with ","
    val convoKey: String,
    // display addresses joined with "|"
    val addresses: String,
    // cached contact display names joined with "|" ("" where unresolved)
    val cachedNames: String = "",
    // cached contact photo URI for 1:1 conversations ("" when none)
    val cachedPhotoUri: String = "",
    val isGroup: Boolean = false,
    val groupMode: Int = GroupMode.BROADCAST,
    val customName: String = "",
    val snippet: String = "",
    val snippetDate: Long = 0,
    val snippetIsMine: Boolean = false,
    val unreadCount: Int = 0,
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val muted: Boolean = false,          // notification still shown, but silent
    val notifBlocked: Boolean = false,   // no notification at all
    val hidden: Boolean = false,         // not in the list; settings > hidden conversations
    val draft: String = "",
    // per-conversation notification sound URI ("" = app default, "silent" = no sound)
    val customTone: String = "",
    // 0 = follow app setting, 1 = vibrate on, 2 = vibrate off
    val vibrateMode: Int = 0,
    // 1 = left out by the whitelist / blacklist: Filtered chats, no alert. Worked
    // out again from the lists by Repo.applyChatFilter; not a setting of its own.
    @ColumnInfo(defaultValue = "0") val filtered: Boolean = false,
    // filtered by the whitelist: shows nowhere at all (a blacklisted chat is in Filtered chats)
    @ColumnInfo(defaultValue = "0") val walled: Boolean = false
) {
    fun addressList(): List<String> = addresses.split("|").filter { it.isNotBlank() }
    fun nameList(): List<String> = cachedNames.split("|")
    fun displayTitle(): String = displayConversationTitle(customName, addresses, cachedNames)
}
private fun displayConversationTitle(customName: String, addresses: String, cachedNames: String): String {
    if (customName.isNotBlank()) return customName
    val addrs = addresses.split("|").filter { it.isNotBlank() }
    val names = cachedNames.split("|")
    return addrs.mapIndexed { i, a -> names.getOrNull(i)?.takeIf { it.isNotBlank() } ?: a }
        .joinToString(", ")
}

@Entity(
    tableName = "messages",
    indices = [
        Index(value = ["convoId", "date"]),
        Index(value = ["deletedAt"]),
        Index(value = ["status"]),
        Index(value = ["telephonyId", "telephonyIsMms"]),
        Index(value = ["filterPass", "convoId"]),
        Index(value = ["inboundPduDigest"])
    ]
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val convoId: Long,
    // sender address for received; joined recipients for sent group messages
    val address: String,
    val body: String,
    val date: Long,
    val isMine: Boolean,
    val status: Int,
    val read: Boolean = true,
    val locked: Boolean = false,
    val deletedAt: Long? = null,
    val isMms: Boolean = false,
    val subId: Int = -1,
    val scheduledAt: Long? = null,
    val blockedByKeyword: Boolean = false,
    // JSON-ish "addr=status,addr=status" per-recipient status for broadcast sends
    val recipientStatuses: String = "",
    /** raw trail of delivery reports received for this message (diagnostics) */
    val deliveryDebug: String = "",
    val elementsExtracted: Boolean = false,
    // reconciliation link to the system telephony provider
    val telephonyId: Long? = null,
    val telephonyIsMms: Boolean = false,
    // An empty token means a queued outgoing row has not been handed to a transport.
    @ColumnInfo(defaultValue = "''") val dispatchToken: String = "",
    // Snapshot the selected broadcast/group semantics at enqueue, not at retry.
    @ColumnInfo(defaultValue = "-1") val dispatchMode: Int = -1,
    @ColumnInfo(defaultValue = "0") val incomingNoticeClaimed: Boolean = false,
    val providerFingerprint: String? = null,
    val inboundPduDigest: String? = null,
    @ColumnInfo(defaultValue = "0") val mmsIncomplete: Boolean = false,
    @ColumnInfo(defaultValue = "0") val mmsNoticeMode: Int = 0,
    @ColumnInfo(defaultValue = "-1") val mmsExpectedParts: Int = -1,
    // a verification code let through from a chat that is not on the whitelist
    @ColumnInfo(defaultValue = "0") val filterPass: Boolean = false,
    // The extracted token is independent of the private original body.
    @ColumnInfo(defaultValue = "''") val filterCode: String = "",
    @ColumnInfo(defaultValue = "0") val blockedAutoReply: Boolean = false,
    @ColumnInfo(defaultValue = "0") val policyRevoked: Boolean = false,
    @ColumnInfo(defaultValue = "0") val automatedReply: Boolean = false,
    @ColumnInfo(defaultValue = "0") val mmsTransferState: Int = 0
)

@Entity(
    tableName = "outgoing_dispatch",
    primaryKeys = ["messageId", "target", "token"],
    indices = [Index(value = ["isMms", "providerId", "providerFingerprint"])],
    foreignKeys = [ForeignKey(entity = MessageEntity::class, parentColumns = ["id"],
        childColumns = ["messageId"], onDelete = ForeignKey.CASCADE)]
)
data class OutgoingDispatch(
    val messageId: Long,
    val target: String,
    val token: String,
    val isMms: Boolean,
    val sent: String,
    val delivered: String,
    val providerId: Long? = null,
    val providerDate: Long? = null,
    val stagedFile: String? = null,
    @ColumnInfo(defaultValue = "0") val handoffState: Int = 0,
    val providerFingerprint: String? = null
)

@Dao
interface OutgoingDispatchDao {
    @Query("SELECT * FROM outgoing_dispatch WHERE isMms = :isMms AND providerId = :providerId AND providerFingerprint = :fingerprint")
    suspend fun byProvider(isMms: Boolean, providerId: Long, fingerprint: String): List<OutgoingDispatch>

    @Query("SELECT * FROM outgoing_dispatch WHERE messageId = :id")
    suspend fun forMessage(id: Long): List<OutgoingDispatch>

    @Query("SELECT * FROM outgoing_dispatch WHERE messageId = :id AND target = :target AND token = :token")
    suspend fun find(id: Long, target: String, token: String): OutgoingDispatch?

    @Query("""UPDATE outgoing_dispatch SET handoffState = 1 WHERE messageId = :id
        AND target = :target AND token = :token AND handoffState = 0""")
    suspend fun startHandoff(id: Long, target: String, token: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(row: OutgoingDispatch)
}

/** Previous releases embedded the carrier locator in body text. Keep
 * those original bytes private for exact legacy manual retrieval only. */
@Entity(tableName = "legacy_mms_stub", foreignKeys = [ForeignKey(entity = MessageEntity::class,
    parentColumns = ["id"], childColumns = ["messageId"], onDelete = ForeignKey.CASCADE)])
data class LegacyMmsStub(
    @PrimaryKey val messageId: Long,
    val originalBody: String
)

@Dao
interface LegacyMmsStubDao {
    @Query("SELECT originalBody FROM legacy_mms_stub WHERE messageId = :messageId")
    suspend fun originalBody(messageId: Long): String?
}

/** Private, durably admitted broadcast work. No live-auto-reply authority is persisted. */
@Entity(tableName = "incoming_events", indices = [Index(value = ["eventKey"], unique = true), Index(value = ["kind", "id"])])
data class IncomingEvent(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val eventKey: String,
    val kind: Int,
    val address: String = "",
    val body: String = "",
    val receivedDate: Long = 0,
    val subId: Int = -1,
    val sentDate: Long = 0,
    val digest: String? = null,
    val payload: ByteArray? = null,
    @ColumnInfo(defaultValue = "0") val providerStarted: Boolean = false,
    val providerId: Long? = null,
    val targetProviderId: Long? = null,
    val localMessageId: Long? = null,
    @ColumnInfo(defaultValue = "0") val attempts: Int = 0,
    @ColumnInfo(defaultValue = "0") val dueAt: Long = 0
)

@Dao
interface IncomingEventDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun admit(row: IncomingEvent): Long

    @Query("SELECT * FROM incoming_events WHERE kind = :kind AND (dueAt <= :now OR dueAt > :now + 90000) ORDER BY id LIMIT :limit")
    suspend fun due(kind: Int, now: Long, limit: Int): List<IncomingEvent>

    @Query("SELECT * FROM incoming_events WHERE eventKey = :key")
    suspend fun byKey(key: String): IncomingEvent?

    @Query("UPDATE incoming_events SET sentDate = 1, dueAt = 0 WHERE eventKey = :key AND kind = 4")
    suspend fun makeManual(key: String): Int

    @Query("SELECT * FROM incoming_events WHERE kind = 4 AND providerId = :providerId")
    suspend fun transfersBySource(providerId: Long): List<IncomingEvent>

    @Query("SELECT * FROM incoming_events WHERE kind = 3 AND targetProviderId = :providerId")
    suspend fun completionByProvider(providerId: Long): List<IncomingEvent>

    @Query("SELECT * FROM incoming_events WHERE id = :id")
    suspend fun byId(id: Long): IncomingEvent?

    @Query("UPDATE incoming_events SET dueAt=0 WHERE kind = :kind")
    suspend fun wakeKind(kind: Int)

    @Query("SELECT COUNT(*) FROM incoming_events WHERE kind = :kind")
    suspend fun countKind(kind: Int): Int

    @Query("SELECT COUNT(*) FROM incoming_events")
    suspend fun count(): Int

    @Query("UPDATE incoming_events SET providerStarted = 1 WHERE id = :id AND providerStarted = 0")
    suspend fun beginProvider(id: Long): Int

    @Query("UPDATE incoming_events SET providerId = :providerId WHERE id = :id")
    suspend fun rememberProvider(id: Long, providerId: Long)

    @Query("UPDATE incoming_events SET targetProviderId = :providerId, payload = :fingerprint WHERE id = :id")
    suspend fun rememberTarget(id: Long, providerId: Long, fingerprint: ByteArray)

    @Query("UPDATE incoming_events SET attempts = attempts + 1, dueAt = :dueAt WHERE id = :id")
    suspend fun postpone(id: Long, dueAt: Long)

    @Query("DELETE FROM incoming_events WHERE id = :id")
    suspend fun remove(id: Long)
}

@Entity(tableName = "parts", indices = [Index(value = ["messageId"])])
data class PartEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val messageId: Long,
    val mimeType: String,
    val filePath: String,
    val fileName: String,
    val size: Long = 0,
    // intrinsic pixel dimensions, learned at ingest (or backfilled at first
    // decode). Rows pre-size EXACTLY from these — a picture whose size is
    // known can never shift the layout when its decode completes.
    val width: Int = 0,
    val height: Int = 0
) {
    fun isImage() = mimeType.startsWith("image/")
    fun isVideo() = mimeType.startsWith("video/")
    fun isAudio() = mimeType.startsWith("audio/")
    fun isVCard() = mimeType.contains("vcard") || fileName.endsWith(".vcf", true)
}

/** Projected media key; not another stored entity or a schema change. */
data class MediaPartRow(@Embedded val part: PartEntity, val mediaDate: Long)

@Entity(tableName = "elements", indices = [Index(value = ["messageId"])])
data class ElementEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val messageId: Long,
    val type: Int,
    val value: String
)

@Entity(tableName = "keywords")
data class KeywordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val keyword: String,
    /** 0 = block from everyone (default); 1 = block only senders NOT in
     *  contacts; 2 = block everyone EXCEPT the listed numbers; 3 = block ONLY
     *  the listed numbers. */
    val mode: Int = 0,
    /** comma-separated numbers/emails for modes 2 and 3 */
    val numbers: String = "",
    val caseSensitive: Boolean = false
)

@Entity(tableName = "contact_names")
data class ContactNameEntity(
    @PrimaryKey val normalizedKey: String,
    val name: String,
    val updatedAt: Long
)

@Fts4(contentEntity = MessageEntity::class)
@Entity(tableName = "messages_fts")
data class MessageFts(
    @ColumnInfo(name = "body") val body: String
)

// ============================== DAOs ==============================

data class BinRow(
    val id: Long, val convoId: Long, val body: String, val date: Long,
    val deletedAt: Long, val isMine: Boolean, val isMms: Boolean, val address: String
)

data class NotificationUnread(val conversations: Int, val total: Int)

data class SearchRow(
    val id: Long, val convoId: Long, val body: String, val date: Long, val isMine: Boolean
)

/** Only the small metadata used for name/number search; never draft or snippet content. */
data class SearchTitle(
    val id: Long, val addresses: String, val cachedNames: String, val customName: String
) {
    fun displayTitle(): String = displayConversationTitle(customName, addresses, cachedNames)
    fun matches(term: String): Boolean = displayTitle().contains(term, ignoreCase = true) ||
        addresses.split("|").any { it.contains(term, ignoreCase = true) }
    fun resultTitle(term: String): String {
        val title = displayTitle()
        if (title.contains(term, ignoreCase = true)) return title
        val matchingAddress = addresses.split("|").firstOrNull { it.contains(term, ignoreCase = true) }
        return if (matchingAddress == null) title else "$title ($matchingAddress)"
    }
}

@Dao
interface ConversationDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(c: ConversationEntity): Long

    @Update
    suspend fun update(c: ConversationEntity)

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun byId(id: Long): ConversationEntity?

    @Query("SELECT hidden FROM conversations WHERE id = :id")
    fun observeHidden(id: Long): kotlinx.coroutines.flow.Flow<Boolean?>

    @Query("SELECT CASE WHEN walled=1 THEN 2 WHEN filtered=1 THEN 1 ELSE 0 END FROM conversations WHERE id=:id")
    fun observeMediaPolicy(id: Long): kotlinx.coroutines.flow.Flow<Int?>

    @Query("SELECT * FROM conversations WHERE convoKey = :key")
    suspend fun byKey(key: String): ConversationEntity?

    @Query("SELECT * FROM conversations WHERE isGroup = 1")
    suspend fun allGroups(): List<ConversationEntity>

    // Visible = not hidden/archived and has at least one live message or a draft
    @Query(
        """SELECT $VISIBLE_CONVERSATION_COLUMNS FROM conversations c WHERE c.hidden = 0 AND c.archived = 0 AND $UNFILTERED_CHAT AND
           (c.draft != '' OR EXISTS(SELECT 1 FROM messages m WHERE m.convoId = c.id AND m.deletedAt IS NULL AND m.blockedByKeyword = 0))"""
    )
    suspend fun visible(): List<ConversationEntity>

    /** Compact final visibility fence for a prepared inbox diff. */
    @Query(
        """SELECT c.id,c.filtered,c.walled FROM conversations c WHERE c.hidden = 0 AND c.archived = 0 AND $UNFILTERED_CHAT AND
           (c.draft != '' OR EXISTS(SELECT 1 FROM messages m WHERE m.convoId = c.id AND m.deletedAt IS NULL AND m.blockedByKeyword = 0))"""
    )
    suspend fun visibleIds(): List<InboxVisibility>

    @Query(
        """SELECT $VISIBLE_CONVERSATION_COLUMNS FROM conversations c WHERE c.hidden = 0 AND c.archived = 1 AND $UNFILTERED_CHAT AND
           EXISTS(SELECT 1 FROM messages m WHERE m.convoId = c.id AND m.deletedAt IS NULL AND m.blockedByKeyword = 0)"""
    )
    suspend fun archivedList(): List<ConversationEntity>

    @Query("SELECT $VISIBLE_CONVERSATION_COLUMNS FROM conversations c WHERE c.hidden = 1 AND (c.walled = 0 OR $HAS_CODE)")
    suspend fun hiddenList(): List<ConversationEntity>

    @Query("""SELECT c.* FROM conversations c WHERE c.filtered = 1 AND c.walled = 0 AND c.hidden = 0 AND
        (c.draft != '' OR EXISTS(SELECT 1 FROM messages m WHERE m.convoId = c.id AND m.deletedAt IS NULL AND m.blockedByKeyword = 0))
        ORDER BY c.snippetDate DESC""")
    suspend fun filteredList(): List<ConversationEntity>

    @Query("UPDATE conversations SET filtered = :v, walled = :walled WHERE id = :id")
    suspend fun setFiltered(id: Long, v: Boolean, walled: Boolean)

    /** Chats that must not be named anywhere, search and pickers included. */
    @Query("SELECT c.id FROM conversations c WHERE c.walled = 1 AND NOT $HAS_CODE")
    suspend fun walledOffIds(): List<Long>

    @Query("SELECT * FROM conversations")
    suspend fun all(): List<ConversationEntity>

    // SQLite lower() is ASCII-only. A coarse predicate is used solely when
    // safe; non-ASCII candidates always get the exact Kotlin comparison.
    // Page compact metadata, rather than materializing every draft/preview.
    @Query("""
        SELECT c.id, c.addresses, c.cachedNames, c.customName FROM conversations c
        WHERE c.id < :before AND c.hidden = :hidden
          AND (:notesEnabled OR c.convoKey != :notesKey) AND $UNFILTERED_CHAT
          AND (:coarse = '' OR instr(lower(c.customName), lower(:coarse)) > 0
            OR instr(lower(c.cachedNames), lower(:coarse)) > 0
            OR instr(lower(c.addresses), lower(:coarse)) > 0
            OR c.customName GLOB '*[^ -~]*' OR c.cachedNames GLOB '*[^ -~]*'
            OR c.addresses GLOB '*[^ -~]*')
        ORDER BY c.id DESC LIMIT :limit
    """)
    suspend fun searchTitlePage(before: Long, hidden: Boolean, notesEnabled: Boolean,
        notesKey: String, coarse: String, limit: Int): List<SearchTitle>

    @Query("""
        SELECT c.id, c.addresses, c.cachedNames, c.customName FROM conversations c
        WHERE c.id IN (:ids) AND c.hidden = :hidden
          AND (:notesEnabled OR c.convoKey != :notesKey) AND $UNFILTERED_CHAT
    """)
    suspend fun searchTitlesByIds(ids: List<Long>, hidden: Boolean, notesEnabled: Boolean,
        notesKey: String): List<SearchTitle>

    @Query("UPDATE conversations SET snippet = :snippet, snippetDate = :date, snippetIsMine = :mine, unreadCount = :unread WHERE id = :id")
    suspend fun updateSummary(id: Long, snippet: String, date: Long, mine: Boolean, unread: Int)

    @Query("UPDATE conversations SET draft = :draft WHERE id = :id")
    suspend fun setDraft(id: Long, draft: String)

    @Query("UPDATE conversations SET pinned = :v WHERE id = :id")
    suspend fun setPinned(id: Long, v: Boolean)

    @Query("UPDATE conversations SET archived = :v WHERE id = :id")
    suspend fun setArchived(id: Long, v: Boolean)

    /** Called only by the transaction admitting a genuinely new visible message.
     * Re-check the exact row and the current conversation flags, not a cached
     * conversation or an unrelated historical OTP pass. */
    @Query("""UPDATE conversations SET archived = 0
        WHERE archived = 1 AND muted = 0 AND hidden = 0
        AND EXISTS(SELECT 1 FROM messages m WHERE m.id = :messageId
            AND m.convoId = conversations.id AND m.deletedAt IS NULL
            AND m.scheduledAt IS NULL AND m.blockedByKeyword = 0 AND m.mmsIncomplete = 0
            AND (conversations.filtered = 0 OR (conversations.walled = 1
                AND m.isMine = 0 AND m.filterPass = 1 AND m.filterCode != '')))""")
    suspend fun unarchiveForNewMessage(messageId: Long): Int

    @Query("UPDATE conversations SET customName = :name WHERE id = :id")
    suspend fun setCustomName(id: Long, name: String)

    @Query("UPDATE conversations SET muted = :v WHERE id = :id")
    suspend fun setMuted(id: Long, v: Boolean)

    @Query("UPDATE conversations SET notifBlocked = :v WHERE id = :id")
    suspend fun setNotifBlocked(id: Long, v: Boolean)

    @Query("UPDATE conversations SET hidden = :v WHERE id = :id")
    suspend fun setHidden(id: Long, v: Boolean)

    @Query("UPDATE conversations SET groupMode = :mode WHERE id = :id")
    suspend fun setGroupMode(id: Long, mode: Int)

    @Query("UPDATE conversations SET cachedNames = :names, cachedPhotoUri = :photo WHERE id = :id")
    suspend fun setCachedNames(id: Long, names: String, photo: String)

    @Query("UPDATE conversations SET customTone = :tone WHERE id = :id")
    suspend fun setCustomTone(id: Long, tone: String)

    @Query(
        """UPDATE conversations SET pinned = :pinned, archived = :archived, muted = :muted,
           notifBlocked = CASE WHEN notifBlocked = 1 THEN 1 ELSE :notifBlocked END,
           hidden = CASE WHEN hidden = 1 THEN 1 ELSE :hidden END, draft = :draft,
           customTone = :customTone, vibrateMode = :vibrateMode, groupMode = :groupMode
           WHERE id = :id"""
    )
    suspend fun applyRestoredSettings(
        id: Long, pinned: Boolean, archived: Boolean, muted: Boolean, notifBlocked: Boolean,
        hidden: Boolean, draft: String, customTone: String, vibrateMode: Int, groupMode: Int
    )

    @Query("UPDATE conversations SET vibrateMode = :mode WHERE id = :id")
    suspend fun setVibrateMode(id: Long, mode: Int)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM conversations")
    suspend fun deleteAll()
}

@Dao
interface MessageDao {
    @Query("UPDATE messages SET mmsTransferState = :state WHERE telephonyIsMms = 1 AND telephonyId = :providerId AND providerFingerprint = :fingerprint AND deletedAt IS NULL AND isMine = 0 AND substr(body,1,length(:marker)) = :marker")
    suspend fun setMmsTransferState(providerId: Long, fingerprint: String, marker: String, state: Int): Int

    @Query("SELECT * FROM messages WHERE inboundPduDigest = :digest LIMIT 1")
    suspend fun byInboundPdu(digest: String): MessageEntity?

    /** Repair only provider-verified identity; preserve read/lock/status/user flags. */
    @Query("UPDATE messages SET address = :address, convoId = :convoId WHERE id = :id")
    suspend fun repairMmsSender(id: Long, address: String, convoId: Long)

    @Query("SELECT EXISTS(SELECT 1 FROM messages LIMIT 1)")
    suspend fun hasAny(): Boolean

    @Insert
    suspend fun insert(m: MessageEntity): Long

    @Update
    suspend fun update(m: MessageEntity)

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun byId(id: Long): MessageEntity?

    @Query("SELECT $VISIBLE_MESSAGE_COLUMNS FROM messages WHERE convoId = :convoId AND id = :id AND " + VISIBLE_THREAD_MESSAGE)
    suspend fun visibleById(convoId: Long, id: Long): MessageEntity?

    @Query("SELECT $VISIBLE_MESSAGE_COLUMNS FROM messages WHERE convoId = :convoId AND id IN (:ids) AND " + VISIBLE_THREAD_MESSAGE)
    suspend fun visibleByIds(convoId: Long, ids: List<Long>): List<MessageEntity>

    @Query(
        "SELECT $VISIBLE_MESSAGE_COLUMNS FROM messages WHERE convoId = :convoId AND " + VISIBLE_THREAD_MESSAGE +
            " AND (date > :fromDate OR (date = :fromDate AND id >= :fromId))" +
            " AND (date < :toDate OR (date = :toDate AND id <= :toId))" +
            " ORDER BY date ASC, id ASC LIMIT :limit"
    )
    suspend fun visibleBetween(
        convoId: Long, fromDate: Long, fromId: Long, toDate: Long, toId: Long, limit: Int
    ): List<MessageEntity>

    // Newest page: DESC then reversed by caller
    @Query("SELECT $VISIBLE_MESSAGE_COLUMNS FROM messages WHERE convoId = :convoId AND " + VISIBLE_THREAD_MESSAGE +
        " ORDER BY date DESC, id DESC LIMIT :limit")
    suspend fun latest(convoId: Long, limit: Int): List<MessageEntity>

    @Query("SELECT $VISIBLE_MESSAGE_COLUMNS FROM messages WHERE convoId = :convoId AND " + VISIBLE_THREAD_MESSAGE +
        " AND (date < :beforeDate OR (date = :beforeDate AND id < :beforeId))" +
        " ORDER BY date DESC, id DESC LIMIT :limit")
    suspend fun olderThan(convoId: Long, beforeDate: Long, beforeId: Long, limit: Int): List<MessageEntity>

    @Query("SELECT $VISIBLE_MESSAGE_COLUMNS FROM messages WHERE convoId = :convoId AND " + VISIBLE_THREAD_MESSAGE +
        " AND (date > :afterDate OR (date = :afterDate AND id > :afterId))" +
        " ORDER BY date ASC, id ASC LIMIT :limit")
    suspend fun newerThan(convoId: Long, afterDate: Long, afterId: Long, limit: Int): List<MessageEntity>

    // ---- backup paging (keyset on id: never loads a whole table) ----
    @Query("SELECT * FROM messages WHERE id > :afterId ORDER BY id ASC LIMIT :limit")
    suspend fun pageAfter(afterId: Long, limit: Int): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE id > :afterId AND isMms = :isMms ORDER BY id ASC LIMIT :limit")
    suspend fun pageAfterOfKind(afterId: Long, isMms: Boolean, limit: Int): List<MessageEntity>

    @Query("SELECT COUNT(*) FROM messages WHERE isMms = :isMms")
    suspend fun countOfKind(isMms: Boolean): Int

    @Query("SELECT COUNT(*) FROM messages WHERE convoId = :convoId AND read = 0 AND " + VISIBLE_THREAD_MESSAGE)
    suspend fun unreadCount(convoId: Long): Int

    @Query("SELECT COUNT(*) FROM messages WHERE convoId = :convoId AND deletedAt IS NULL AND blockedByKeyword = 0 AND read = 0 AND $CODE_PASS")
    suspend fun unreadPassCount(convoId: Long): Int

    @Query("SELECT $VISIBLE_MESSAGE_COLUMNS FROM messages WHERE convoId = :convoId AND $CODE_PASS AND " + VISIBLE_THREAD_MESSAGE +
        " ORDER BY date DESC, id DESC LIMIT 1")
    suspend fun newestPass(convoId: Long): MessageEntity?

    @Query("SELECT DISTINCT convoId FROM messages WHERE filterPass=1 OR filterCode!=''")
    suspend fun chatsWithPasses(): List<Long>

    @Query("UPDATE messages SET filterPass=0,filterCode='' WHERE filterPass=1 OR filterCode!=''")
    suspend fun clearPasses()

    @Query("UPDATE messages SET filterPass = CASE WHEN :code != '' THEN 1 ELSE 0 END, filterCode = :code WHERE id=:id AND isMine=0")
    suspend fun setFilterProjection(id: Long, code: String)

    @Query("SELECT * FROM messages WHERE convoId=:convoId AND id>:afterId AND isMine=0 AND deletedAt IS NULL AND blockedByKeyword=0 ORDER BY id LIMIT :limit")
    suspend fun projectionPage(convoId: Long, afterId: Long, limit: Int): List<MessageEntity>

    @Query("UPDATE messages SET policyRevoked=1 WHERE id=:id AND isMine=1")
    suspend fun markPolicyRevoked(id: Long): Int

    @Query("UPDATE messages SET policyRevoked=0 WHERE id=:id AND isMine=1 AND blockedAutoReply=0")
    suspend fun clearPolicyRevoked(id: Long): Int

    @Query("SELECT * FROM messages WHERE id>:afterId AND isMine=1 AND deletedAt IS NULL AND status IN (1,6,8,9) AND policyRevoked=0 ORDER BY id LIMIT :limit")
    suspend fun policyPendingPage(afterId: Long, limit: Int): List<MessageEntity>


    @Query("SELECT COUNT(*) FROM messages WHERE deletedAt IS NULL AND blockedByKeyword = 0 AND read = 0")
    suspend fun totalUnread(): Int

    @Query("SELECT COUNT(DISTINCT convoId) FROM messages WHERE deletedAt IS NULL AND blockedByKeyword = 0 AND read = 0")
    suspend fun unreadConvoCount(): Int

    @Query("""
        SELECT COUNT(DISTINCT m.convoId) AS conversations, COUNT(*) AS total
        FROM messages m JOIN conversations c ON c.id = m.convoId
        WHERE m.read = 0 AND m.deletedAt IS NULL AND m.blockedByKeyword = 0
        AND c.hidden = 0 AND c.notifBlocked = 0 AND (c.filtered = 0 OR (c.walled=1 AND m.isMine=0 AND m.filterPass=1 AND m.filterCode!=''))
    """)
    suspend fun notificationUnread(): NotificationUnread

    @Query("""
        UPDATE messages SET read = 1
        WHERE read = 0 AND deletedAt IS NULL AND blockedByKeyword = 0
        AND convoId IN (SELECT id FROM conversations WHERE hidden = 0 AND notifBlocked = 0
            AND (filtered = 0 OR (walled=1 AND messages.isMine=0 AND messages.filterPass=1 AND messages.filterCode!='')))
    """)
    suspend fun markNotificationUnreadRead()

    @Query("UPDATE messages SET read = 1 WHERE read = 0")
    suspend fun markAllRead()

    // Same visibility filter as the write. Only exact identity metadata leaves Room.
    @Query("""SELECT id, convoId, telephonyId, telephonyIsMms, providerFingerprint FROM messages
        WHERE read = 0 AND isMine = 0 AND deletedAt IS NULL AND blockedByKeyword = 0
        AND telephonyId IS NOT NULL AND providerFingerprint IS NOT NULL
        AND $NOT_WALLED AND (:convoId IS NULL OR convoId = :convoId)
        AND (:shade = 0 OR convoId IN (SELECT id FROM conversations WHERE hidden = 0 AND notifBlocked = 0
            AND (filtered = 0 OR (walled=1 AND messages.isMine=0 AND messages.filterPass=1 AND messages.filterCode!=''))))""")
    suspend fun nativeReadTargets(convoId: Long?, shade: Boolean): List<NativeReadTarget>

    @Query("""SELECT id, convoId, telephonyId, telephonyIsMms, providerFingerprint FROM messages
        WHERE convoId = :convoId AND id IN (:ids) AND read = 0 AND isMine = 0
        AND deletedAt IS NULL AND blockedByKeyword = 0
        AND telephonyId IS NOT NULL AND providerFingerprint IS NOT NULL AND $NOT_WALLED""")
    suspend fun exactNativeReadTargets(convoId: Long, ids: List<Long>): List<NativeReadTarget>

    @Query("""UPDATE messages SET read = 1
        WHERE convoId = :convoId AND read = 0 AND $VISIBLE_THREAD_MESSAGE""")
    suspend fun markVisibleThreadRead(convoId: Long): Int

    @Query("""UPDATE messages SET read = 0 WHERE id = (
        SELECT id FROM messages WHERE convoId = :convoId AND isMine = 0
        AND $VISIBLE_THREAD_MESSAGE ORDER BY date DESC, id DESC LIMIT 1
    )""")
    suspend fun markNewestVisibleIncomingUnread(convoId: Long): Int

    @Query("SELECT * FROM messages WHERE isMms = 1 AND body = :placeholder AND deletedAt IS NULL")
    suspend fun placeholderMms(placeholder: String): List<MessageEntity>

    @Query(
        """UPDATE messages SET read = 1 WHERE convoId = :convoId AND read = 0
           AND (date < :date OR (date = :date AND id <= :id))"""
    )
    suspend fun markReadUpTo(convoId: Long, date: Long, id: Long): Int

    @Query("UPDATE messages SET read = 1 WHERE convoId = :convoId AND read = 0 AND deletedAt IS NULL AND blockedByKeyword = 0 AND isMine = 0 AND id IN (:ids)")
    suspend fun markExactRead(convoId: Long, ids: List<Long>): Int

    @Query(
        """SELECT id FROM messages WHERE convoId = :convoId AND read = 0
           AND $VISIBLE_THREAD_MESSAGE ORDER BY date, id LIMIT 1"""
    )
    suspend fun firstUnreadId(convoId: Long): Long?

    @Query(
        """SELECT $VISIBLE_MESSAGE_COLUMNS FROM messages WHERE convoId = :convoId AND $VISIBLE_THREAD_MESSAGE
           ORDER BY date DESC, id DESC LIMIT 1"""
    )
    suspend fun newest(convoId: Long): MessageEntity?

    @Query("SELECT * FROM messages WHERE convoId=:convoId AND deletedAt IS NULL AND blockedByKeyword=0 ORDER BY date DESC,id DESC LIMIT 1")
    suspend fun newestRaw(convoId: Long): MessageEntity?

    /** A future scheduled row is not an actual reply to an incoming SMS.
     * Also exclude canceled, interrupted, and local-note outgoing rows,
     * in line with the exact outbound-after veto. All live incoming rows
     * remain relevant, including hidden-by-whitelist content. */
    @Query("""SELECT * FROM messages WHERE convoId=:convoId AND deletedAt IS NULL AND blockedByKeyword=0
        AND (isMine=0 OR (scheduledAt IS NULL AND status NOT IN (5,6,10,12,13,14)))
        ORDER BY date DESC,id DESC LIMIT 1""")
    suspend fun newestForAutoReply(convoId: Long): MessageEntity?

    /** The newest search-visible preview of each matched title, fetched in one batched query. */
    @Query("""
        SELECT m.id AS id, m.convoId AS convoId, CASE WHEN c.walled = 1 THEN m.filterCode ELSE m.body END AS body, m.date AS date, m.isMine AS isMine
        FROM conversations c JOIN messages m ON m.id = (
            SELECT sm.id FROM messages sm WHERE sm.convoId = c.id
            AND sm.deletedAt IS NULL AND sm.blockedByKeyword = 0
            AND ((c.walled = 0 AND c.filtered = 0) OR (c.walled = 1 AND sm.filterPass = 1 AND sm.filterCode != ''))
            ORDER BY sm.date DESC, sm.id DESC LIMIT 1)
        WHERE c.id IN (:ids) AND c.hidden = :hidden
          AND (:notesEnabled OR c.convoKey != :notesKey)
        ORDER BY m.date DESC, m.id DESC
    """)
    suspend fun searchTitlePreviews(ids: List<Long>, hidden: Boolean, notesEnabled: Boolean,
        notesKey: String): List<SearchRow>

    /** Recheck the exact message under the same search scope before leaving the results. */
    @Query("""
        SELECT m.id AS id, m.convoId AS convoId, CASE WHEN c.walled = 1 THEN m.filterCode ELSE m.body END AS body, m.date AS date, m.isMine AS isMine
        FROM messages m JOIN conversations c ON c.id = m.convoId
        WHERE m.convoId = :convoId AND m.id = :id AND m.deletedAt IS NULL
          AND m.blockedByKeyword = 0 AND c.hidden = :hidden
          AND (:notesEnabled OR c.convoKey != :notesKey) AND ((c.walled = 0 AND c.filtered = 0) OR (c.walled = 1 AND m.filterPass = 1 AND m.filterCode != ''))
    """)
    suspend fun searchVisibleById(convoId: Long, id: Long, hidden: Boolean, notesEnabled: Boolean,
        notesKey: String): SearchRow?

    // A local outbox row can be inserted after the source even when wall time moved back.
    @Query("""SELECT EXISTS(SELECT 1 FROM messages
        WHERE convoId IN (:sourceConvoId, :destinationConvoId) AND isMine = 1
        AND deletedAt IS NULL AND scheduledAt IS NULL AND status NOT IN (5, 10, 12)
        AND (date > :sourceDate OR (id > :sourceId AND (date = :sourceDate OR telephonyId IS NULL))))""")
    suspend fun hasOutboundAfter(sourceConvoId: Long, destinationConvoId: Long, sourceId: Long, sourceDate: Long): Boolean

    @Query("""SELECT EXISTS(SELECT 1 FROM messages WHERE convoId IN (:sourceConvoId,:destinationConvoId) AND isMine=1
        AND id != :exceptId AND deletedAt IS NULL AND scheduledAt IS NULL AND status NOT IN (5,10,12)
        AND (date>:sourceDate OR (id>:sourceId AND (date=:sourceDate OR telephonyId IS NULL))))""")
    suspend fun hasOutboundAfterExcept(sourceConvoId: Long, destinationConvoId: Long, sourceId: Long, sourceDate: Long, exceptId: Long): Boolean

    @Query("UPDATE messages SET read = 1 WHERE convoId = :convoId AND read = 0")
    suspend fun markThreadRead(convoId: Long)

    /** Same as markThreadRead, but returns how many rows changed. */
    @Query("UPDATE messages SET read = 1 WHERE convoId = :convoId AND read = 0")
    suspend fun markThreadReadCount(convoId: Long): Int

    @Query("UPDATE messages SET read = :read WHERE id = :id")
    suspend fun setRead(id: Long, read: Boolean)

    @Query("UPDATE messages SET status = :status WHERE id = :id")
    suspend fun setStatus(id: Long, status: Int)

    @Query("UPDATE messages SET locked = :locked WHERE id = :id")
    suspend fun setLocked(id: Long, locked: Boolean)

    @Query(
        """SELECT * FROM messages WHERE isMine = 1 AND isMms = 0 AND deletedAt IS NULL
           AND date > :since ORDER BY date DESC LIMIT 20"""
    )
    suspend fun recentMineSms(since: Long): List<MessageEntity>

    /** every row of one chat, bin included (notes carry-over) */
    @Query("SELECT * FROM messages WHERE convoId = :convoId ORDER BY date, id")
    suspend fun allInConvo(convoId: Long): List<MessageEntity>

    /** the oldest sent text in [convoId] with this exact body,
     *  in the window, that no echo has been paired with yet */
    @Query(
        """SELECT * FROM messages WHERE convoId = :convoId AND isMine = 1 AND isMms = 0
           AND deletedAt IS NULL AND body = :body AND date BETWEEN :from AND :to
           AND deliveryDebug NOT LIKE '%[self-echo]%' ORDER BY date ASC, id ASC LIMIT 1"""
    )
    suspend fun unpairedSelfSent(convoId: Long, body: String, from: Long, to: Long): MessageEntity?

    @Query("UPDATE messages SET deliveryDebug = deliveryDebug || :line WHERE id = :id")
    suspend fun appendDeliveryDebug(id: Long, line: String)

    @Query("UPDATE messages SET deliveryDebug = :v WHERE id = :id")
    suspend fun setDeliveryDebug(id: Long, v: String)

    @Query("""SELECT COUNT(*) FROM parts JOIN messages ON parts.messageId = messages.id
        WHERE messages.convoId = :convoId AND messages.convoId NOT IN ($WALLED_CHATS) AND messages.deletedAt IS NULL AND messages.blockedByKeyword=0 AND (parts.mimeType LIKE 'image/%'
        OR parts.mimeType LIKE 'video/%' OR parts.mimeType LIKE 'audio/%')""")
    suspend fun mediaCountForConvo(convoId: Long): Int

    @Query("UPDATE messages SET recipientStatuses = :v WHERE id = :id")
    suspend fun setRecipientStatuses(id: Long, v: String)

    // Delete = move to recycle bin. Lock status is cleared on delete (per app policy).
    @Query("UPDATE messages SET deletedAt = :now, locked = 0, " + REVOKE_BIN_SEND +
        " WHERE id = :id AND deletedAt IS NULL")
    suspend fun softDelete(id: Long, now: Long): Int

    // Deleting a chat that shows only its code must not take the unseen texts along.
    // The visible rows a thread deletion can hit — read first so their telephony
    // backing rows can be purged too (stops re-import resurrection)
    @Query("SELECT * FROM messages WHERE convoId = :convoId AND deletedAt IS NULL AND (:includeLocked = 1 OR locked = 0) AND $NOT_WALLED")
    suspend fun threadMessagesForDelete(convoId: Long, includeLocked: Int): List<MessageEntity>

    /** Read reports are allowed for this exact set of visible, locally read, received MMS only. */
    @Query("""SELECT * FROM messages WHERE convoId = :convoId AND id IN (:ids) AND read = 1
        AND deletedAt IS NULL AND blockedByKeyword = 0 AND isMine = 0 AND isMms = 1
        AND mmsIncomplete = 0 AND telephonyIsMms = 1 AND telephonyId > 0 AND subId >= 0 AND date >= :since
        AND convoId IN (SELECT id FROM conversations WHERE hidden = 0 AND notifBlocked = 0 AND filtered = 0)""")
    suspend fun readReceiptCandidates(convoId: Long, ids: List<Long>, since: Long): List<MessageEntity>

    @Query("SELECT COUNT(*) FROM messages WHERE convoId = :convoId AND deletedAt IS NULL AND blockedByKeyword = 0")
    suspend fun countInConvo(convoId: Long): Int

    // Use one high-water ID and page by date/id. Never materialize every
    // old row or use a changing OFFSET after deleting a page.
    @Query("SELECT COALESCE(MAX(id), 0) FROM messages")
    suspend fun retentionLatestId(): Long

    @Query("SELECT id, date FROM messages WHERE convoId = :convoId AND id <= :maxId AND " + RETENTION_HISTORY +
        " ORDER BY date DESC, id DESC LIMIT 1 OFFSET :offset")
    suspend fun retentionAnchor(convoId: Long, maxId: Long, offset: Int): RetentionKey?

    @Query("SELECT id, date FROM messages WHERE convoId = :convoId AND id <= :maxId AND " + RETENTION_HISTORY +
        " AND (date < :date OR (date = :date AND id < :id)) ORDER BY date DESC, id DESC LIMIT :limit")
    suspend fun retentionPage(convoId: Long, maxId: Long, date: Long, id: Long, limit: Int): List<RetentionKey>

    @Query("SELECT * FROM messages WHERE id = :id AND " + RETENTION_HISTORY)
    suspend fun retentionVictim(id: Long): MessageEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE convoId = :convoId AND id <= :maxId AND " +
        RETENTION_HISTORY + " AND (date > :date OR (date = :date AND id > :id)) " +
        " ORDER BY date DESC, id DESC LIMIT 1 OFFSET :offset)")
    suspend fun stillBeyondRetention(convoId: Long, maxId: Long, date: Long, id: Long, offset: Int): Boolean

    @Query(
        """SELECT COUNT(*) FROM messages WHERE convoId = :convoId AND $VISIBLE_THREAD_MESSAGE
           AND (date < :beforeDate OR (date = :beforeDate AND id < :beforeId))"""
    )
    suspend fun countOlderThan(convoId: Long, beforeDate: Long, beforeId: Long): Int

    @Query(
        """SELECT COUNT(*) FROM messages WHERE convoId = :convoId AND $VISIBLE_THREAD_MESSAGE
           AND (date > :afterDate OR (date = :afterDate AND id > :afterId))"""
    )
    suspend fun countNewerThan(convoId: Long, afterDate: Long, afterId: Long): Int

    @Query("SELECT DISTINCT convoId FROM messages WHERE status IN (6, 13) AND deletedAt IS NULL")
    suspend fun convoIdsWithScheduled(): List<Long>

    @Query("SELECT COUNT(*) FROM messages WHERE convoId = :convoId AND deletedAt IS NULL AND locked = 1 AND $NOT_WALLED")
    suspend fun lockedCount(convoId: Long): Int

    @Query("UPDATE messages SET deletedAt = NULL, " + REVOKE_BIN_SEND +
        " WHERE id = :id AND deletedAt = :deletedAt")
    suspend fun restore(id: Long, deletedAt: Long): Int

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun hardDelete(id: Long)

    @Query("SELECT * FROM messages WHERE isMine = 1 AND address LIKE '%@%' AND date >= :cutoff ORDER BY date DESC")
    suspend fun ownEmailSince(cutoff: Long): List<MessageEntity>

    @Query("SELECT id FROM messages WHERE id > :after AND id <= :maxId AND deletedAt < :cutoff ORDER BY id LIMIT :limit")
    suspend fun expiredBinPage(cutoff: Long, after: Long, maxId: Long, limit: Int): List<Long>

    @Query(
        """SELECT m.id AS id, m.convoId AS convoId, m.body AS body, m.date AS date, m.deletedAt AS deletedAt,
                  m.isMine AS isMine, m.isMms AS isMms, m.address AS address
           FROM messages m WHERE m.deletedAt IS NOT NULL AND $NOT_WALLED_LIST ORDER BY m.deletedAt DESC"""
    )
    suspend fun binList(): List<BinRow>

    @Query(
        """SELECT m.id AS id, m.convoId AS convoId, m.body AS body, m.date AS date, m.deletedAt AS deletedAt,
                  m.isMine AS isMine, m.isMms AS isMms, m.address AS address
           FROM messages m WHERE m.blockedByKeyword = 1 AND m.deletedAt IS NULL AND $NOT_WALLED_LIST ORDER BY m.date DESC"""
    )
    suspend fun blockedList(): List<BinRow>

    @Query("UPDATE messages SET blockedByKeyword = 0 WHERE id = :id")
    suspend fun unblock(id: Long)

    @Query("SELECT * FROM messages WHERE status = 6 AND deletedAt IS NULL")
    suspend fun scheduled(): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE elementsExtracted = 0 AND deletedAt IS NULL LIMIT :limit")
    suspend fun needingExtraction(limit: Int): List<MessageEntity>

    @Query("UPDATE messages SET elementsExtracted = 1 WHERE id = :id")
    suspend fun markExtracted(id: Long)

    @Query("SELECT COUNT(*) FROM messages WHERE elementsExtracted = 0 AND deletedAt IS NULL")
    suspend fun extractionBacklog(): Int

    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE telephonyId = :tId AND telephonyIsMms = :isMms)")
    suspend fun existsByTelephonyId(tId: Long, isMms: Boolean): Boolean

    @Query("SELECT * FROM messages WHERE telephonyId = :tId AND telephonyIsMms = :isMms")
    suspend fun providerCandidates(tId: Long, isMms: Boolean): List<MessageEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE inboundPduDigest = :digest)")
    suspend fun hasInboundPdu(digest: String): Boolean

    @Query("""UPDATE messages SET telephonyId = :tId, telephonyIsMms = :isMms,
        providerFingerprint = :fingerprint WHERE id = :id""")
    suspend fun linkProvider(id: Long, tId: Long, isMms: Boolean, fingerprint: String?)


    @Query("SELECT * FROM messages WHERE telephonyId = :tId AND telephonyIsMms = 1 LIMIT 1")
    suspend fun byTelephonyMms(tId: Long): MessageEntity?

    @Query("""UPDATE messages SET incomingNoticeClaimed = 1 WHERE id = :id AND isMine = 0
        AND deletedAt IS NULL AND read = 0 AND incomingNoticeClaimed = 0 AND mmsIncomplete = 0""")
    suspend fun claimIncomingNotice(id: Long): Int

    @Query("UPDATE messages SET blockedByKeyword = 1 WHERE id = :id AND deletedAt IS NULL")
    suspend fun blockByKeyword(id: Long)

    @Query("""UPDATE messages SET mmsIncomplete = :incomplete
        WHERE id = :id AND providerFingerprint = :fingerprint AND deletedAt IS NULL""")
    suspend fun setMmsIncomplete(id: Long, fingerprint: String, incomplete: Boolean)

    // A real callback may promote an unclaimed legacy/recovery notice, but
    // neither replay nor a late callback may revive an already claimed arrival.
    @Query("""UPDATE messages SET mmsNoticeMode = CASE
        WHEN mmsNoticeMode = 2 AND :mode = 3 THEN 4 ELSE :mode END
        WHERE id = :id AND providerFingerprint = :fingerprint AND deletedAt IS NULL
        AND incomingNoticeClaimed = 0
        AND (mmsNoticeMode = 0 OR (mmsNoticeMode IN (1,2) AND :mode IN (3,4)))""")
    suspend fun rememberMmsNotice(id: Long, fingerprint: String, mode: Int)

    @Query("""UPDATE messages SET mmsExpectedParts = :count, mmsIncomplete = 1
        WHERE id = :id AND providerFingerprint = :fingerprint AND deletedAt IS NULL AND mmsExpectedParts < 0""")
    suspend fun requireMmsParts(id: Long, fingerprint: String, count: Int)

    @Query("""SELECT EXISTS(SELECT 1 FROM messages WHERE telephonyId = :providerId
        AND telephonyIsMms = 1 AND isMine = 0 AND deletedAt IS NULL AND mmsNoticeMode != 0
        AND incomingNoticeClaimed = 0 AND read = 0 AND mmsIncomplete = 0)""")
    suspend fun hasDeferredMmsNotice(providerId: Long): Boolean

    @Query("SELECT * FROM messages WHERE telephonyId = :tId AND telephonyIsMms = :isMms LIMIT 1")
    suspend fun byTelephonyId(tId: Long, isMms: Boolean): MessageEntity?

    // download stubs carry their transaction id inside the encoded body; a
    // downloaded copy matches its stub on that substring, whatever telephony
    // row each is linked to
    @Query("SELECT * FROM messages WHERE deletedAt IS NULL AND body LIKE :pattern")
    suspend fun messagesWithBodyLike(pattern: String): List<MessageEntity>

    @Query(
        """SELECT * FROM messages WHERE convoId = :convoId AND isMine = 1 AND isMms = :isMms
           AND telephonyId IS NULL AND deletedAt IS NULL AND date BETWEEN :lo AND :hi"""
    )
    suspend fun unlinkedOutgoing(convoId: Long, isMms: Boolean, lo: Long, hi: Long): List<MessageEntity>

    @Query("UPDATE messages SET telephonyId = :tId, telephonyIsMms = :isMms, providerFingerprint = NULL WHERE id = :id")
    suspend fun setTelephonyId(id: Long, tId: Long, isMms: Boolean)

    @Query("UPDATE messages SET telephonyId = NULL, providerFingerprint = NULL WHERE id = :id")
    suspend fun clearTelephonyId(id: Long)

    @Query("DELETE FROM messages WHERE telephonyId = :tId AND telephonyIsMms = :isMms AND id != :keepId")
    suspend fun deleteOthersByTelephony(tId: Long, isMms: Boolean, keepId: Long)

    @Query("""UPDATE messages SET dispatchToken = :token WHERE id = :id AND isMine = 1
        AND deletedAt IS NULL AND status = 1 AND dispatchToken = ''""")
    suspend fun claimDispatch(id: Long, token: String): Int

    @Query("SELECT * FROM messages WHERE deletedAt IS NULL AND isMine = 1 AND status IN (1, 9) AND id > :after ORDER BY id LIMIT 100")
    suspend fun recoveringOutgoing(after: Long): List<MessageEntity>

    @Query("""UPDATE messages SET status = :next, recipientStatuses = :statuses WHERE id = :id
        AND status IN (1, 9) AND dispatchToken = :token""")
    suspend fun finishOutgoingRecovery(id: Long, token: String, next: Int, statuses: String): Int

    @Query("""UPDATE messages SET status = 5 WHERE id = :id AND isMine = 1
        AND deletedAt IS NULL AND status IN (1, 9) AND dispatchToken = ''""")
    suspend fun cancelQueuedDispatch(id: Long): Int

    @Query("""UPDATE messages SET status = 1, scheduledAt = NULL, date = :date,
        address = :recipients, isMms = :mms WHERE id = :id
        AND isMine = 1 AND deletedAt IS NULL AND scheduledAt IS NOT NULL
        AND ((:sendNow AND status IN (6, 13, 14)) OR
            (status = 6 AND scheduledAt BETWEEN :earliest AND :date))""")
    suspend fun claimScheduled(id: Long, date: Long, recipients: String, mms: Boolean, sendNow: Boolean, earliest: Long): Int

    @Query("""UPDATE messages SET status = 12, scheduledAt = NULL WHERE id = :id AND status = 6
        AND isMine = 1 AND deletedAt IS NULL AND scheduledAt IS NOT NULL AND scheduledAt <= :now""")
    suspend fun interruptDueSchedule(id: Long, now: Long): Int

    @Query("""UPDATE messages SET status = 13 WHERE id = :id AND status = 6
        AND isMine = 1 AND deletedAt IS NULL AND scheduledAt IS NOT NULL AND scheduledAt < :earliest""")
    suspend fun holdMissedSchedule(id: Long, earliest: Long): Int

    @Query("""UPDATE messages SET status = 14 WHERE id = :id AND status = 6
        AND isMine = 1 AND deletedAt IS NULL AND scheduledAt = :at""")
    suspend fun markScheduleAlarmFailed(id: Long, at: Long): Int

    @Query("""UPDATE messages SET status = 6 WHERE id = :id AND status = 14
        AND isMine = 1 AND deletedAt IS NULL AND scheduledAt = :at AND scheduledAt > :now""")
    suspend fun restoreScheduleAlarm(id: Long, at: Long, now: Long): Int

    @Query("""UPDATE messages SET status = 13 WHERE id = :id AND status = 14
        AND isMine = 1 AND deletedAt IS NULL AND scheduledAt = :at AND scheduledAt <= :now""")
    suspend fun holdUnarmedSchedule(id: Long, at: Long, now: Long): Int

    @Query("DELETE FROM messages WHERE id = :id AND status IN (6, 13, 14) AND isMine = 1 AND deletedAt IS NULL")
    suspend fun deleteScheduled(id: Long): Int

    @Query("""UPDATE messages SET status = 1, dispatchToken = '', date = :date
        WHERE id = :id AND isMine = 1 AND deletedAt IS NULL AND status = :expectedStatus""")
    suspend fun claimRetry(id: Long, expectedStatus: Int, date: Long): Int

    @Query("""SELECT id FROM messages WHERE status = 8 AND isMine = 1
        AND deletedAt IS NULL ORDER BY id""")
    suspend fun pendingAutomaticRetryIds(): List<Long>

    @Query("""UPDATE messages SET status = 4 WHERE id = :id AND status = 8
        AND isMine = 1 AND deletedAt IS NULL""")
    suspend fun cancelAutomaticRetry(id: Long): Int

    @Query("UPDATE messages SET status = 1 WHERE id = :id AND status = 9 AND dispatchToken = ''")
    suspend fun finishCompression(id: Long): Int

    @Query("UPDATE messages SET date = :date WHERE id = :id")
    suspend fun setDate(id: Long, date: Long)

    @Query("UPDATE messages SET body = :body WHERE id = :id")
    suspend fun updateBody(id: Long, body: String)

    @Query(
        """SELECT EXISTS(SELECT 1 FROM messages WHERE convoId = :convoId AND isMine = :mine
           AND body = :body AND date BETWEEN :from AND :to)"""
    )
    suspend fun existsSimilar(convoId: Long, mine: Boolean, body: String, from: Long, to: Long): Boolean

    @Query("""SELECT EXISTS(SELECT 1 FROM messages WHERE convoId = :convoId AND isMine = :mine
        AND isMms = :mms AND body = :body AND date BETWEEN :from AND :to
        AND (telephonyId IS NULL OR deletedAt IS NOT NULL))""")
    suspend fun unlinkedOrDeletedNear(convoId: Long, mine: Boolean, mms: Boolean, body: String, from: Long, to: Long): Boolean

    /** incoming copy from the same sender with the same text in a time window */
    @Query(
        """SELECT EXISTS(SELECT 1 FROM messages WHERE convoId = :convoId AND isMine = 0
           AND address = :address AND body = :body AND date BETWEEN :from AND :to)"""
    )
    suspend fun existsSimilarFrom(convoId: Long, address: String, body: String, from: Long, to: Long): Boolean

    @Query(
        """SELECT m.id AS id, m.convoId AS convoId, m.body AS body, m.date AS date, m.isMine AS isMine
           FROM messages m JOIN messages_fts f ON m.id = f.rowid JOIN conversations c ON c.id = m.convoId
           WHERE messages_fts MATCH :query AND m.deletedAt IS NULL AND m.blockedByKeyword = 0 AND c.hidden = :hidden
           AND c.walled=0 AND c.filtered=0 AND (:notesEnabled OR c.convoKey!=:notesKey)
           ORDER BY m.date DESC,m.id DESC LIMIT 100"""
    )
    suspend fun search(query: String, hidden: Boolean = false, notesEnabled: Boolean = true, notesKey: String = NotesChat.KEY): List<SearchRow>

    @Query("""SELECT m.id AS id,m.convoId AS convoId,m.filterCode AS body,m.date AS date,m.isMine AS isMine
        FROM messages m JOIN conversations c ON m.convoId=c.id
        WHERE c.walled=1 AND c.hidden=:hidden AND m.isMine=0 AND m.filterPass=1 AND m.filterCode!=''
        AND m.deletedAt IS NULL AND m.blockedByKeyword=0 AND (:notesEnabled OR c.convoKey!=:notesKey)
        AND :term!='' AND instr(lower(m.filterCode),lower(:term))>0
        ORDER BY m.date DESC,m.id DESC LIMIT 100""")
    suspend fun searchCodes(term: String, hidden: Boolean = false, notesEnabled: Boolean = true, notesKey: String = NotesChat.KEY): List<SearchRow>

    @Query("SELECT COUNT(*) FROM messages")
    suspend fun count(): Int

    @Query("SELECT * FROM messages")
    suspend fun allMessages(): List<MessageEntity>

    @Query("DELETE FROM messages")
    suspend fun deleteAll()
}

@Dao
interface PartDao {

    @Query("UPDATE parts SET filePath = :path, mimeType = :mime, fileName = :name, size = :size WHERE id = :id")
    suspend fun updateFile(id: Long, path: String, mime: String, name: String, size: Long)

    @Query("""UPDATE parts SET filePath = :path, mimeType = :mime, fileName = :name, size = :size
        WHERE id = :id AND filePath = :original AND messageId IN
        (SELECT id FROM messages WHERE id = :messageId AND status = :compressing AND deletedAt IS NULL)""")
    suspend fun replaceCompressedFile(id: Long, messageId: Long, original: String, path: String,
        mime: String, name: String, size: Long, compressing: Int = MsgStatus.COMPRESSING): Int

    @Insert
    suspend fun insert(p: PartEntity): Long

    @Query("SELECT * FROM parts WHERE messageId = :messageId")
    suspend fun byMessage(messageId: Long): List<PartEntity>

    /** how many part rows use this file (notes: move only an unused file) */
    @Query("SELECT COUNT(*) FROM parts WHERE filePath = :path")
    suspend fun countByPath(path: String): Int

    @Query("SELECT * FROM parts WHERE messageId IN (:ids)")
    suspend fun byMessages(ids: List<Long>): List<PartEntity>

    @Query("""SELECT p.* FROM parts p JOIN messages m ON m.id=p.messageId WHERE m.id IN (:ids)
        AND m.deletedAt IS NULL AND m.blockedByKeyword=0 AND $NOT_WALLED_LIST""")
    suspend fun visibleByMessages(ids: List<Long>): List<PartEntity>

    @Query("UPDATE parts SET width = :w, height = :h WHERE id = :id")
    suspend fun setDims(id: Long, w: Int, h: Int)

    @Query("""UPDATE parts SET width = :w, height = :h
        WHERE id = :id AND messageId = :messageId AND filePath = :path AND size = :size
            AND mimeType = :mime AND (width <= 0 OR height <= 0)""")
    suspend fun backfillDims(id: Long, messageId: Long, path: String, size: Long, mime: String, w: Int, h: Int)

    @Query("SELECT * FROM parts WHERE width = 0 AND mimeType LIKE 'image/%'")
    suspend fun needingDims(): List<PartEntity>

    @Query("SELECT * FROM parts WHERE width = 0 AND mimeType LIKE 'image/%' AND id > :after ORDER BY id LIMIT 64")
    suspend fun needingDimsPage(after: Long): List<PartEntity>

    // Visual media only, newest first (viewer: right = older, left = newer).
    @Query(VISIBLE_MEDIA)
    fun mediaForConvo(convoId: Long): kotlinx.coroutines.flow.Flow<List<PartEntity>>

    @Query(MEDIA_ROWS + " AND p.id=:partId")
    suspend fun mediaAnchor(convoId: Long, partId: Long): MediaPartRow?

    @Query(MEDIA_ROWS + " ORDER BY m.date DESC,p.id DESC LIMIT 1")
    suspend fun latestMedia(convoId: Long): MediaPartRow?

    @Query(MEDIA_ROWS + MEDIA_NEWER + " ORDER BY m.date ASC,p.id ASC LIMIT :limit")
    suspend fun newerMedia(convoId: Long, date: Long, id: Long, limit: Int): List<MediaPartRow>

    @Query(MEDIA_ROWS + MEDIA_OLDER + " ORDER BY m.date DESC,p.id DESC LIMIT :limit")
    suspend fun olderMedia(convoId: Long, date: Long, id: Long, limit: Int): List<MediaPartRow>

    @Query("SELECT COUNT(*)" + MEDIA_VISIBILITY)
    suspend fun mediaCount(convoId: Long): Int

    @Query("SELECT COUNT(*)" + MEDIA_VISIBILITY + MEDIA_NEWER)
    suspend fun countNewerMedia(convoId: Long, date: Long, id: Long): Int

    @Query(VISIBLE_PARTS + " AND p.id = :partId")
    suspend fun visiblePart(convoId: Long, partId: Long): PartEntity?

    @Query("DELETE FROM parts WHERE messageId = :messageId")
    suspend fun deleteByMessage(messageId: Long)

    @Query("SELECT * FROM parts")
    suspend fun allParts(): List<PartEntity>

    @Query("""SELECT p.* FROM parts p JOIN messages m ON m.id = p.messageId
        WHERE p.id > :after AND m.isMine = 0 AND m.isMms = 1 AND m.telephonyIsMms = 1
        AND m.telephonyId IS NOT NULL AND m.deletedAt IS NULL
        ORDER BY p.id LIMIT 64""")
    suspend fun incomingCachePage(after: Long): List<PartEntity>

    // backup paging; parts belong to MMS messages only
    @Query("SELECT * FROM parts WHERE id > :afterId ORDER BY id ASC LIMIT :limit")
    suspend fun pageAfter(afterId: Long, limit: Int): List<PartEntity>

    @Query("SELECT COUNT(*) FROM parts")
    suspend fun count(): Int

    @Query("DELETE FROM parts")
    suspend fun deleteAll()
}

@Dao
interface ElementDao {
    @Insert
    suspend fun insertAll(items: List<ElementEntity>)

    @Query("SELECT * FROM elements WHERE messageId = :messageId")
    suspend fun byMessage(messageId: Long): List<ElementEntity>

    @Query("SELECT * FROM elements WHERE messageId IN (:ids)")
    suspend fun byMessages(ids: List<Long>): List<ElementEntity>

    @Query("""SELECT e.* FROM elements e JOIN messages m ON m.id=e.messageId WHERE m.id IN (:ids)
        AND m.deletedAt IS NULL AND m.blockedByKeyword=0 AND $NOT_WALLED_LIST""")
    suspend fun visibleByMessages(ids: List<Long>): List<ElementEntity>

    @Query("DELETE FROM elements WHERE messageId = :messageId")
    suspend fun deleteByMessage(messageId: Long)

    @Query("SELECT * FROM elements")
    suspend fun allElements(): List<ElementEntity>

    // backup paging, limited to the messages of the chosen kind(s)
    @Query(
        """SELECT elements.* FROM elements JOIN messages ON elements.messageId = messages.id
           WHERE elements.id > :afterId AND (:kind = 0 OR (:kind = 1 AND messages.isMms = 0)
           OR (:kind = 2 AND messages.isMms = 1))
           ORDER BY elements.id ASC LIMIT :limit"""
    )
    suspend fun pageAfter(afterId: Long, kind: Int, limit: Int): List<ElementEntity>

    @Query("SELECT COUNT(*) FROM elements")
    suspend fun count(): Int

    @Query("DELETE FROM elements")
    suspend fun deleteAll()
}

@Dao
interface KeywordDao {
    @Insert
    suspend fun insert(k: KeywordEntity)

    @androidx.room.Update
    suspend fun update(k: KeywordEntity)

    @Query("SELECT * FROM keywords ORDER BY keyword")
    suspend fun all(): List<KeywordEntity>

    @Query("DELETE FROM keywords WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM keywords")
    suspend fun deleteAll()
}

@Dao
interface ContactNameDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(c: ContactNameEntity)

    @Query("SELECT * FROM contact_names WHERE normalizedKey = :key")
    suspend fun byKey(key: String): ContactNameEntity?

    @Query("DELETE FROM contact_names")
    suspend fun clear()
}

// ============================== Database ==============================

val MIGRATION_9_10 = object : androidx.room.migration.Migration(9, 10) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE outgoing_dispatch ADD COLUMN handoffState INTEGER NOT NULL DEFAULT 0")
        // A v9 record cannot prove Android had not received a pending attempt.
        db.execSQL("UPDATE outgoing_dispatch SET handoffState = 1")
        db.execSQL("ALTER TABLE messages ADD COLUMN incomingNoticeClaimed INTEGER NOT NULL DEFAULT 0")
        db.execSQL("""UPDATE messages SET incomingNoticeClaimed = 1
            WHERE isMine = 0 AND telephonyIsMms = 1
            AND instr(body, char(1) || 'nova-mms-stub' || char(1)) != 1""")
    }
}

val MIGRATION_8_9 = object : androidx.room.migration.Migration(8, 9) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        val fields = db.query("PRAGMA table_info(messages)").use { c ->
            val name = c.getColumnIndexOrThrow("name")
            buildSet { while (c.moveToNext()) add(c.getString(name)) }
        }
        if ("dispatchToken" !in fields) db.execSQL("ALTER TABLE messages ADD COLUMN dispatchToken TEXT NOT NULL DEFAULT ''")
        if ("dispatchMode" !in fields) db.execSQL("ALTER TABLE messages ADD COLUMN dispatchMode INTEGER NOT NULL DEFAULT -1")
        // No legacy in-flight send is known to be cancelable or safe to resubmit.
        db.execSQL("UPDATE messages SET dispatchToken = 'legacy' WHERE status IN (1, 9) AND dispatchToken = ''")
        db.execSQL("""CREATE TABLE IF NOT EXISTS outgoing_dispatch (
            messageId INTEGER NOT NULL, target TEXT NOT NULL, token TEXT NOT NULL,
            isMms INTEGER NOT NULL, sent TEXT NOT NULL, delivered TEXT NOT NULL,
            providerId INTEGER, providerDate INTEGER, stagedFile TEXT,
            PRIMARY KEY(messageId, target),
            FOREIGN KEY(messageId) REFERENCES messages(id) ON UPDATE NO ACTION ON DELETE CASCADE)""")
    }
}

val MIGRATION_7_8 = object : androidx.room.migration.Migration(7, 8) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        // idempotent per the MIGRATION_6_7 lesson below
        val have = HashSet<String>()
        db.query("PRAGMA table_info(`parts`)").use { c ->
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) if (nameIdx >= 0) have.add(c.getString(nameIdx))
        }
        if ("width" !in have) {
            db.execSQL("ALTER TABLE parts ADD COLUMN width INTEGER NOT NULL DEFAULT 0")
        }
        if ("height" !in have) {
            db.execSQL("ALTER TABLE parts ADD COLUMN height INTEGER NOT NULL DEFAULT 0")
        }
    }
}

val MIGRATION_6_7 = object : androidx.room.migration.Migration(6, 7) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        // IDEMPOTENT on purpose: a device in the field ended up with this
        // column already present while the schema version was still 6 (the
        // process died between the ALTER and Room committing the version),
        // and the blind ALTER then threw "duplicate column name" on every
        // open — a permanent startup crash loop. Check first; every future
        // ADD COLUMN migration must do the same.
        val exists = db.query("PRAGMA table_info(`messages`)").use { c ->
            val nameIdx = c.getColumnIndex("name")
            var found = false
            while (c.moveToNext()) {
                if (nameIdx >= 0 && c.getString(nameIdx) == "recipientStatuses") {
                    found = true; break
                }
            }
            found
        }
        if (!exists) {
            db.execSQL("ALTER TABLE messages ADD COLUMN recipientStatuses TEXT NOT NULL DEFAULT ''")
        }
    }
}

val MIGRATION_5_6 = object : androidx.room.migration.Migration(5, 6) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE conversations ADD COLUMN customName TEXT NOT NULL DEFAULT ''")
    }
}

val MIGRATION_4_5 = object : androidx.room.migration.Migration(4, 5) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE keywords ADD COLUMN mode INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE keywords ADD COLUMN numbers TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE keywords ADD COLUMN caseSensitive INTEGER NOT NULL DEFAULT 0")
    }
}

val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE messages ADD COLUMN deliveryDebug TEXT NOT NULL DEFAULT ''")
    }
}

val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE conversations ADD COLUMN customTone TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE conversations ADD COLUMN vibrateMode INTEGER NOT NULL DEFAULT 0")
    }
}

@Database(
    entities = [
        ConversationEntity::class, MessageEntity::class, PartEntity::class,
        ElementEntity::class, KeywordEntity::class, ContactNameEntity::class, MessageFts::class, OutgoingDispatch::class, IncomingEvent::class, LegacyMmsStub::class
    ],
    version = 15,
    exportSchema = true
)
abstract class AppDb : RoomDatabase() {
    abstract fun conversations(): ConversationDao
    abstract fun messages(): MessageDao
    abstract fun dispatches(): OutgoingDispatchDao
    abstract fun incomingEvents(): IncomingEventDao
    abstract fun legacyMmsStubs(): LegacyMmsStubDao
    abstract fun parts(): PartDao
    abstract fun elements(): ElementDao
    abstract fun keywords(): KeywordDao
    abstract fun contactNames(): ContactNameDao

    companion object {
        private val MIGRATION_10_11 = object : androidx.room.migration.Migration(10, 11) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN providerFingerprint TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN inboundPduDigest TEXT")
                db.execSQL("ALTER TABLE outgoing_dispatch ADD COLUMN providerFingerprint TEXT")
            }
        }

        private val MIGRATION_11_12 = object : androidx.room.migration.Migration(11, 12) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN mmsIncomplete INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN mmsNoticeMode INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN mmsExpectedParts INTEGER NOT NULL DEFAULT -1")
            }
        }

        private val MIGRATION_12_13 = object : androidx.room.migration.Migration(12, 13) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE conversations ADD COLUMN filtered INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE conversations ADD COLUMN walled INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN filterPass INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_13_14 = object : androidx.room.migration.Migration(13, 14) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                val fields = db.query("PRAGMA table_info(messages)").use { c ->
                    val name = c.getColumnIndexOrThrow("name")
                    buildSet { while (c.moveToNext()) add(c.getString(name)) }
                }
                if ("filterCode" !in fields) db.execSQL("ALTER TABLE messages ADD COLUMN filterCode TEXT NOT NULL DEFAULT ''")
                if ("blockedAutoReply" !in fields) db.execSQL("ALTER TABLE messages ADD COLUMN blockedAutoReply INTEGER NOT NULL DEFAULT 0")
                if ("policyRevoked" !in fields) db.execSQL("ALTER TABLE messages ADD COLUMN policyRevoked INTEGER NOT NULL DEFAULT 0")
                if ("automatedReply" !in fields) db.execSQL("ALTER TABLE messages ADD COLUMN automatedReply INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_filterPass_convoId ON messages(filterPass,convoId)")
                // Boolean-only legacy passes never authorize raw text. Repo reclassifies
                // after loading preferences; any interrupted upgrade fails closed.
                db.execSQL("UPDATE messages SET filterPass=0,filterCode='' WHERE filterPass=1 OR filterCode!=''")
                db.execSQL("UPDATE conversations SET snippet='' WHERE walled=1")
            }
        }

        internal val MIGRATION_14_15 = object : androidx.room.migration.Migration(14, 15) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN mmsTransferState INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_inboundPduDigest ON messages(inboundPduDigest)")
                db.execSQL("CREATE TABLE IF NOT EXISTS legacy_mms_stub (messageId INTEGER PRIMARY KEY NOT NULL, originalBody TEXT NOT NULL, FOREIGN KEY(messageId) REFERENCES messages(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                val marker = MmsStub.pendingBody()
                // Preserve exact original bytes privately; derived URL elements
                // and user-visible FTS content must not expose transport locators.
                db.execSQL("INSERT INTO legacy_mms_stub(messageId,originalBody) SELECT id,body FROM messages WHERE isMine=0 AND isMms=1 AND substr(body,1,length(?))=? AND length(body)>length(?)", arrayOf(marker, marker, marker))
                db.execSQL("UPDATE messages SET body=?, elementsExtracted=1, filterPass=0, filterCode='' WHERE id IN (SELECT messageId FROM legacy_mms_stub)", arrayOf(marker))
                db.execSQL("DELETE FROM elements WHERE messageId IN (SELECT messageId FROM legacy_mms_stub)")
                // Preserve every old attempt; new retries no longer overwrite
                // the original exact provider/callback identity.
                db.execSQL("CREATE TABLE outgoing_dispatch_v15 (messageId INTEGER NOT NULL, target TEXT NOT NULL, token TEXT NOT NULL, isMms INTEGER NOT NULL, sent TEXT NOT NULL, delivered TEXT NOT NULL, providerId INTEGER, providerDate INTEGER, stagedFile TEXT, handoffState INTEGER NOT NULL DEFAULT 0, providerFingerprint TEXT, PRIMARY KEY(messageId,target,token), FOREIGN KEY(messageId) REFERENCES messages(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("INSERT INTO outgoing_dispatch_v15 (messageId,target,token,isMms,sent,delivered,providerId,providerDate,stagedFile,handoffState,providerFingerprint) SELECT messageId,target,token,isMms,sent,delivered,providerId,providerDate,stagedFile,handoffState,providerFingerprint FROM outgoing_dispatch")
                db.execSQL("DROP TABLE outgoing_dispatch")
                db.execSQL("ALTER TABLE outgoing_dispatch_v15 RENAME TO outgoing_dispatch")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_outgoing_dispatch_isMms_providerId_providerFingerprint ON outgoing_dispatch(isMms,providerId,providerFingerprint)")
                db.execSQL("CREATE TABLE IF NOT EXISTS incoming_events (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, eventKey TEXT NOT NULL, kind INTEGER NOT NULL, address TEXT NOT NULL, body TEXT NOT NULL, receivedDate INTEGER NOT NULL, subId INTEGER NOT NULL, sentDate INTEGER NOT NULL, digest TEXT, payload BLOB, providerStarted INTEGER NOT NULL DEFAULT 0, providerId INTEGER, targetProviderId INTEGER, localMessageId INTEGER, attempts INTEGER NOT NULL DEFAULT 0, dueAt INTEGER NOT NULL DEFAULT 0)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_incoming_events_eventKey ON incoming_events(eventKey)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_incoming_events_kind_id ON incoming_events(kind,id)")
            }
        }

        @Volatile private var instance: AppDb? = null
        fun get(context: Context): AppDb = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, AppDb::class.java, "dsms.db")
                .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15)
                .openHelperFactory(PreservingOpenHelperFactory)
                .build().also { instance = it }
        }
    }
}
