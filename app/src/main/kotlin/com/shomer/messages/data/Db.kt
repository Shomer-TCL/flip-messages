package com.shomer.messages.data

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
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

// Canonical eligibility for opening a message or one of its attachments in a conversation.
//
// With the whitelist on, a chat that is not on it is "walled": it shows nowhere in the app. Its
// messages are kept, unread as they came, and come back when it is added or the whitelist is off.
// The only things of a walled chat that show are a verification code that was let through and,
// inside the chat itself, what was written from this phone.
private const val HAS_CODE = "EXISTS(SELECT 1 FROM messages p WHERE p.convoId = c.id " +
    "AND p.filterPass = 1 AND p.deletedAt IS NULL AND p.blockedByKeyword = 0)"
/** On the lists' good side, or holding a verification code that was let through. */
private const val UNFILTERED_CHAT = "(c.filtered = 0 OR $HAS_CODE)"
private const val WALLED_CHATS = "SELECT w.id FROM conversations w WHERE w.walled = 1"
private const val NOT_WALLED = "(isMine = 1 OR filterPass = 1 OR convoId NOT IN ($WALLED_CHATS))"
private const val NOT_WALLED_LIST = "(m.filterPass = 1 OR m.convoId NOT IN ($WALLED_CHATS))"
private const val VISIBLE_THREAD_MESSAGE = "deletedAt IS NULL AND blockedByKeyword = 0 AND $NOT_WALLED"
private const val VISIBLE_PARTS = "SELECT p.* FROM parts p JOIN messages m ON p.messageId = m.id " +
    "WHERE m.convoId = :convoId AND m.deletedAt IS NULL AND m.blockedByKeyword = 0 " +
    "AND (m.isMine = 1 OR $NOT_WALLED_LIST)"
private const val VISIBLE_MEDIA = VISIBLE_PARTS +
    " AND (p.mimeType LIKE 'image/%' OR p.mimeType LIKE 'video/%')" +
    " ORDER BY m.date DESC, p.id DESC"
private const val RETENTION_HISTORY = "deletedAt IS NULL AND locked = 0 AND mmsIncomplete = 0 AND ((isMine = 0 AND read = 1) OR (isMine = 1 AND status IN (" +
    MsgStatus.SENT + ", " + MsgStatus.DELIVERED + ", " + MsgStatus.READ_BY_RECIPIENT + ")))"

data class RetentionKey(val id: Long, val date: Long)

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
    fun displayTitle(): String {
        if (customName.isNotBlank()) return customName
        val addrs = addressList()
        val names = nameList()
        val parts = addrs.mapIndexed { i, a -> names.getOrNull(i)?.takeIf { it.isNotBlank() } ?: a }
        return parts.joinToString(", ")
    }
}

@Entity(
    tableName = "messages",
    indices = [
        Index(value = ["convoId", "date"]),
        Index(value = ["deletedAt"]),
        Index(value = ["status"]),
        Index(value = ["telephonyId", "telephonyIsMms"])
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
    @ColumnInfo(defaultValue = "0") val filterPass: Boolean = false
)

@Entity(
    tableName = "outgoing_dispatch",
    primaryKeys = ["messageId", "target"],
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

    @Query("SELECT * FROM conversations WHERE convoKey = :key")
    suspend fun byKey(key: String): ConversationEntity?

    @Query("SELECT * FROM conversations WHERE isGroup = 1")
    suspend fun allGroups(): List<ConversationEntity>

    // Visible = not hidden/archived and has at least one live message or a draft
    @Query(
        """SELECT c.* FROM conversations c WHERE c.hidden = 0 AND c.archived = 0 AND $UNFILTERED_CHAT AND
           (c.draft != '' OR EXISTS(SELECT 1 FROM messages m WHERE m.convoId = c.id AND m.deletedAt IS NULL AND m.blockedByKeyword = 0))"""
    )
    suspend fun visible(): List<ConversationEntity>

    @Query(
        """SELECT c.* FROM conversations c WHERE c.hidden = 0 AND c.archived = 1 AND $UNFILTERED_CHAT AND
           EXISTS(SELECT 1 FROM messages m WHERE m.convoId = c.id AND m.deletedAt IS NULL AND m.blockedByKeyword = 0)"""
    )
    suspend fun archivedList(): List<ConversationEntity>

    @Query("SELECT c.* FROM conversations c WHERE c.hidden = 1 AND (c.walled = 0 OR $HAS_CODE)")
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

    @Query("UPDATE conversations SET snippet = :snippet, snippetDate = :date, snippetIsMine = :mine, unreadCount = :unread WHERE id = :id")
    suspend fun updateSummary(id: Long, snippet: String, date: Long, mine: Boolean, unread: Int)

    @Query("UPDATE conversations SET draft = :draft WHERE id = :id")
    suspend fun setDraft(id: Long, draft: String)

    @Query("UPDATE conversations SET pinned = :v WHERE id = :id")
    suspend fun setPinned(id: Long, v: Boolean)

    @Query("UPDATE conversations SET archived = :v WHERE id = :id")
    suspend fun setArchived(id: Long, v: Boolean)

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

    @Query("SELECT * FROM messages WHERE convoId = :convoId AND id = :id AND " + VISIBLE_THREAD_MESSAGE)
    suspend fun visibleById(convoId: Long, id: Long): MessageEntity?

    @Query("SELECT * FROM messages WHERE convoId = :convoId AND id IN (:ids) AND " + VISIBLE_THREAD_MESSAGE)
    suspend fun visibleByIds(convoId: Long, ids: List<Long>): List<MessageEntity>

    @Query(
        "SELECT * FROM messages WHERE convoId = :convoId AND " + VISIBLE_THREAD_MESSAGE +
            " AND (date > :fromDate OR (date = :fromDate AND id >= :fromId))" +
            " AND (date < :toDate OR (date = :toDate AND id <= :toId))" +
            " ORDER BY date ASC, id ASC LIMIT :limit"
    )
    suspend fun visibleBetween(
        convoId: Long, fromDate: Long, fromId: Long, toDate: Long, toId: Long, limit: Int
    ): List<MessageEntity>

    // Newest page: DESC then reversed by caller
    @Query("SELECT * FROM messages WHERE convoId = :convoId AND " + VISIBLE_THREAD_MESSAGE +
        " ORDER BY date DESC, id DESC LIMIT :limit")
    suspend fun latest(convoId: Long, limit: Int): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE convoId = :convoId AND " + VISIBLE_THREAD_MESSAGE +
        " AND (date < :beforeDate OR (date = :beforeDate AND id < :beforeId))" +
        " ORDER BY date DESC, id DESC LIMIT :limit")
    suspend fun olderThan(convoId: Long, beforeDate: Long, beforeId: Long, limit: Int): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE convoId = :convoId AND " + VISIBLE_THREAD_MESSAGE +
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

    @Query("SELECT COUNT(*) FROM messages WHERE convoId = :convoId AND deletedAt IS NULL AND blockedByKeyword = 0 AND read = 0 AND filterPass = 1")
    suspend fun unreadPassCount(convoId: Long): Int

    @Query("SELECT * FROM messages WHERE convoId = :convoId AND filterPass = 1 AND " + VISIBLE_THREAD_MESSAGE +
        " ORDER BY date DESC, id DESC LIMIT 1")
    suspend fun newestPass(convoId: Long): MessageEntity?

    @Query("SELECT DISTINCT convoId FROM messages WHERE filterPass = 1")
    suspend fun chatsWithPasses(): List<Long>

    @Query("UPDATE messages SET filterPass = 0 WHERE filterPass = 1")
    suspend fun clearPasses()

    @Query("SELECT COUNT(*) FROM messages WHERE deletedAt IS NULL AND blockedByKeyword = 0 AND read = 0")
    suspend fun totalUnread(): Int

    @Query("SELECT COUNT(DISTINCT convoId) FROM messages WHERE deletedAt IS NULL AND blockedByKeyword = 0 AND read = 0")
    suspend fun unreadConvoCount(): Int

    @Query("""
        SELECT COUNT(DISTINCT m.convoId) AS conversations, COUNT(*) AS total
        FROM messages m JOIN conversations c ON c.id = m.convoId
        WHERE m.read = 0 AND m.deletedAt IS NULL AND m.blockedByKeyword = 0
        AND c.hidden = 0 AND c.notifBlocked = 0 AND (c.filtered = 0 OR m.filterPass = 1)
    """)
    suspend fun notificationUnread(): NotificationUnread

    @Query("""
        UPDATE messages SET read = 1
        WHERE read = 0 AND deletedAt IS NULL AND blockedByKeyword = 0
        AND convoId IN (SELECT id FROM conversations WHERE hidden = 0 AND notifBlocked = 0
            AND (filtered = 0 OR messages.filterPass = 1))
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
            AND (filtered = 0 OR messages.filterPass = 1)))""")
    suspend fun nativeReadTargets(convoId: Long?, shade: Boolean): List<NativeReadTarget>

    @Query("""SELECT id, convoId, telephonyId, telephonyIsMms, providerFingerprint FROM messages
        WHERE convoId = :convoId AND id IN (:ids) AND read = 0 AND isMine = 0
        AND deletedAt IS NULL AND blockedByKeyword = 0
        AND telephonyId IS NOT NULL AND providerFingerprint IS NOT NULL""")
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
        """SELECT * FROM messages WHERE convoId = :convoId AND $VISIBLE_THREAD_MESSAGE
           ORDER BY date DESC, id DESC LIMIT 1"""
    )
    suspend fun newest(convoId: Long): MessageEntity?

    // A local outbox row can be inserted after the source even when wall time moved back.
    @Query("""SELECT EXISTS(SELECT 1 FROM messages
        WHERE convoId IN (:sourceConvoId, :destinationConvoId) AND isMine = 1
        AND deletedAt IS NULL AND scheduledAt IS NULL AND status NOT IN (5, 10, 12)
        AND (date > :sourceDate OR (id > :sourceId AND (date = :sourceDate OR telephonyId IS NULL))))""")
    suspend fun hasOutboundAfter(sourceConvoId: Long, destinationConvoId: Long, sourceId: Long, sourceDate: Long): Boolean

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
        WHERE messages.convoId = :convoId AND $NOT_WALLED AND (parts.mimeType LIKE 'image/%'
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

    @Query("""UPDATE messages SET mmsNoticeMode = :mode
        WHERE id = :id AND providerFingerprint = :fingerprint AND deletedAt IS NULL AND mmsNoticeMode = 0""")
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
           AND (c.walled = 0 OR m.filterPass = 1)
           ORDER BY m.date DESC LIMIT 100"""
    )
    suspend fun search(query: String, hidden: Boolean = false): List<SearchRow>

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
        ElementEntity::class, KeywordEntity::class, ContactNameEntity::class, MessageFts::class, OutgoingDispatch::class
    ],
    version = 13,
    exportSchema = true
)
abstract class AppDb : RoomDatabase() {
    abstract fun conversations(): ConversationDao
    abstract fun messages(): MessageDao
    abstract fun dispatches(): OutgoingDispatchDao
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

        @Volatile private var instance: AppDb? = null
        fun get(context: Context): AppDb = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, AppDb::class.java, "dsms.db")
                .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13)
                .openHelperFactory(PreservingOpenHelperFactory)
                .build().also { instance = it }
        }
    }
}
