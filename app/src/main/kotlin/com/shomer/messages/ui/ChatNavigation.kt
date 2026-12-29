package com.shomer.messages.ui

import android.app.Activity
import android.content.Intent
import android.os.SystemClock
import com.shomer.messages.R
import java.lang.ref.WeakReference
import java.util.UUID

/** All chat entry sources carry the same explicit, exact destination. */
internal data class ChatRoute(
    val conversation: Long,
    val targetMessage: Long = -1L,
    val atBox: Boolean = false,
    val secureSource: Boolean = false,
    val filteredGrant: String? = null,
    val shareToken: String? = null,
)

/** No caller outside the app may turn exported Main's raw extras into an
 * authorized route. Tickets are random, bounded, one-use and in-process. */
internal class ChatRouteTickets(private val now: () -> Long, private val capacity: Int = 8) {
    data class Request(val serial: Long, val route: ChatRoute)
    private data class Entry(val request: Request, val issued: Long)
    private val entries = LinkedHashMap<String, Entry>()
    private var serial = 0L
    fun issue(route: ChatRoute): Pair<String, Request> {
        check(route.conversation > 0)
        entries.entries.removeAll { now() - it.value.issued !in 0..30_000L }
        while (entries.size >= capacity) entries.remove(entries.keys.first())
        val request = Request(++serial, route)
        return UUID.randomUUID().toString().also { entries[it] = Entry(request, now()) } to request
    }
    fun take(ticket: String?): Request? {
        val entry = ticket?.let(entries::remove) ?: return null
        return entry.request.takeIf { now() - entry.issued in 0..30_000L && current(it.serial) }
    }
    fun current(candidate: Long): Boolean = serial == 0L || candidate == serial
    fun cancel(ticket: String) { entries.remove(ticket) }
    fun invalidate() { ++serial; entries.clear() }
}

internal class InboxChatRouteState : androidx.lifecycle.ViewModel() {
    var pending: ChatRouteTickets.Request? = null
}

internal object ChatNavigation {
    private const val EXTRA_TICKET = "private_chat_route_ticket"
    private const val EXTRA_SERIAL = "private_chat_route_serial"
    private const val EXTRA_CANONICAL = "private_chat_route_canonical"
    private const val EXTRA_INSPECTION = "private_chat_route_inspection"
    private val tickets = ChatRouteTickets(SystemClock::elapsedRealtime)
    private var main = WeakReference<MainActivity>(null)
    private val threads = LinkedHashSet<ThreadActivity>()

    fun mainCreated(activity: MainActivity) { main = WeakReference(activity) }
    fun threadCreated(activity: ThreadActivity) { threads.add(activity) }
    fun threadDestroyed(activity: ThreadActivity) { threads.remove(activity) }
    fun consume(intent: Intent): ChatRouteTickets.Request? =
        tickets.take(intent.getStringExtra(EXTRA_TICKET)).also { intent.removeExtra(EXTRA_TICKET) }

    fun fromIntent(intent: Intent): ChatRoute = ChatRoute(
        intent.getLongExtra(ThreadActivity.EXTRA_CONVO_ID, -1),
        intent.getLongExtra(ThreadActivity.EXTRA_TARGET_MESSAGE_ID, -1),
        intent.getBooleanExtra(ThreadActivity.EXTRA_AT_BOX, false),
        intent.getBooleanExtra(ConversationPrivacy.EXTRA_SECURE_SOURCE, false),
        intent.getStringExtra(FilteredThreadAccess.EXTRA),
        intent.getStringExtra(ThreadShareHandoff.EXTRA_TOKEN)
    )

    fun canonical(intent: Intent): Boolean = intent.getBooleanExtra(EXTRA_CANONICAL, false)
    fun inspection(intent: Intent): Boolean = intent.getBooleanExtra(EXTRA_INSPECTION, false)
    fun current(intent: Intent): Boolean = tickets.current(intent.getLongExtra(EXTRA_SERIAL, -1L))
    fun current(request: ChatRouteTickets.Request): Boolean = tickets.current(request.serial)

    private fun threadIntent(from: Activity, request: ChatRouteTickets.Request, inspection: Boolean = false) =
        Intent(from, ThreadActivity::class.java).apply {
            val r = request.route
            putExtra(ThreadActivity.EXTRA_CONVO_ID, r.conversation)
            putExtra(ThreadActivity.EXTRA_TARGET_MESSAGE_ID, r.targetMessage)
            putExtra(ThreadActivity.EXTRA_AT_BOX, r.atBox)
            putExtra(ConversationPrivacy.EXTRA_SECURE_SOURCE, r.secureSource)
            putExtra(FilteredThreadAccess.EXTRA, r.filteredGrant)
            putExtra(ThreadShareHandoff.EXTRA_TOKEN, r.shareToken)
            putExtra(EXTRA_SERIAL, request.serial)
            putExtra(EXTRA_CANONICAL, !inspection)
            putExtra(EXTRA_INSPECTION, inspection)
        }

    private fun busy(from: Activity): Boolean {
        DsmsToast.makeText(from, R.string.chat_navigation_busy, android.widget.Toast.LENGTH_SHORT).show()
        return false
    }

    /** A held admission's explicit Inspect command is the sole deliberate
     * return-to-composer route, not a generic notification stack exception. */
    fun open(from: Activity, route: ChatRoute, inspect: Boolean = false, keepOrigin: Boolean = false): Boolean {
        if (route.conversation <= 0 || from.isFinishing || from.isDestroyed) return false
        // Preserve only the actual internal list that authorized this route.
        // Settings can be opened by Android independently of Main's task;
        // that legitimate private list must remain the Back destination.
        val returnToOrigin = keepOrigin && when (from) {
            is SearchActivity -> true
            is com.shomer.messages.ui.settings.HiddenConversationsActivity -> route.secureSource
            is com.shomer.messages.ui.settings.FilteredChatsActivity ->
                route.secureSource && route.filteredGrant != null
            else -> false
        }
        if (keepOrigin && !returnToOrigin) return false
        val root = main.get()?.takeUnless { it.isDestroyed || it.isFinishing }
        val existing = threads.filterNot { it.isFinishing || it.isDestroyed }
        val same = existing.singleOrNull()?.takeIf {
            !inspect && !keepOrigin && it.navigationConversation() == route.conversation &&
                canonical(it.intent) && !it.isTaskRoot && route.filteredGrant == null &&
                root != null && it.taskId == root.taskId
        }
        // Never finish a different draft owner before it has made its own
        // exact durable checkpoint. The caller that just handed off a share
        // or a receipt owns its explicit finish after successful routing.
        if (existing.any { it !== same && !it.prepareForNavigation() }) return busy(from)
        if (!inspect &&
            !ComposeActivity.prepareTaskForChatNavigation(root?.taskId, from)) return busy(from)
        val (ticket, request) = tickets.issue(route)
        return try {
            when {
                same != null -> {
                    // The current identity already belongs to Main's task.
                    // Deliver an exact new route to its existing activity;
                    // CLEAR_TOP removes a stale viewer, never another draft.
                    tickets.cancel(ticket)
                    // Use the existing Activity's own task token. NEW_TASK
                    // from a different task could match the shared affinity
                    // of an unrelated external composer instead.
                    same.startActivity(threadIntent(same, request).addFlags(
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                }
                inspect || returnToOrigin -> {
                    tickets.cancel(ticket)
                    // Search or an explicitly unlocked list is a useful Back
                    // destination, unlike an arbitrary previously open chat.
                    from.startActivity(threadIntent(from, request, inspection = inspect))
                    existing.forEach { it.finish() }
                }
                from is MainActivity -> {
                    tickets.cancel(ticket)
                    from.acceptChatRoute(request)
                    existing.forEach { it.finish() }
                }
                else -> {
                    from.startActivity(Intent(from, MainActivity::class.java)
                        .putExtra(EXTRA_TICKET, ticket)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP))
                    // Legacy threads in a separate task cannot remain as
                    // phantom copies. Their draft checkpoint succeeded above.
                    existing.filter { root == null || it.taskId != root.taskId }.forEach { it.finish() }
                }
            }
            true
        } catch (_: Exception) {
            tickets.cancel(ticket)
            DsmsToast.makeText(from, R.string.thread_message_unavailable,
                android.widget.Toast.LENGTH_SHORT).show()
            false
        }
    }

    /** Internal home/list entry is also an editor transition. Do not let
     * a Messages key or summary alert clear an undurable draft or staging job. */
    fun home(from: Activity): Boolean {
        if (from.isFinishing || from.isDestroyed) return false
        val existing = threads.filterNot { it.isFinishing || it.isDestroyed }
        if (existing.any { !it.prepareForNavigation() }) return busy(from)
        val root = main.get()?.takeUnless { it.isDestroyed || it.isFinishing }
        if (!ComposeActivity.prepareTaskForChatNavigation(root?.taskId, from)) return busy(from)
        return try {
            tickets.invalidate()
            from.startActivity(Intent(from, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP))
            existing.filter { root == null || it.taskId != root.taskId }.forEach { it.finish() }
            true
        } catch (_: Exception) {
            DsmsToast.makeText(from, R.string.chat_navigation_busy, android.widget.Toast.LENGTH_SHORT).show()
            false
        }
    }

    fun launchFromMain(activity: MainActivity, request: ChatRouteTickets.Request) {
        if (current(request)) activity.startActivity(threadIntent(activity, request))
    }
}
