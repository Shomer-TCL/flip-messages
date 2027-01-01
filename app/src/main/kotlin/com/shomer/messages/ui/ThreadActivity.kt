package com.shomer.messages.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import coil.dispose
import coil.load
import coil.request.videoFrameMillis
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.room.invalidationTrackerFlow
import androidx.room.withTransaction
import com.shomer.messages.R
import com.shomer.messages.data.ChangeBus
import com.shomer.messages.data.ConversationEntity
import com.shomer.messages.data.GroupMode
import com.shomer.messages.data.MessageEntity
import com.shomer.messages.data.MsgStatus
import com.shomer.messages.data.Repo
import com.shomer.messages.databinding.ActivityThreadBinding
import com.shomer.messages.notify.NotificationHelper
import com.shomer.messages.sms.Sender
import com.shomer.messages.util.Formatters
import com.shomer.messages.util.MessageReactions
import com.shomer.messages.util.Perf
import com.shomer.messages.util.PhoneUtils
import com.shomer.messages.util.Prefs
import com.shomer.messages.util.ReactionSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.io.File
import kotlin.coroutines.resume

class ThreadActivity : BaseActivity(), com.shomer.messages.ui.ChatBackground.Host {

    companion object {
        const val EXTRA_CONVO_ID = "convo_id"
        const val EXTRA_FROM_ALERT = "from_alert"
        /** Opened to write to this number: land in the text box even when messages are waiting to be read. */
        const val EXTRA_AT_BOX = "at_box"
        /** Pause between forwarded messages (and between chats). */
        const val FORWARD_GAP_MS = 1000L
        private const val REQ_CHAT_BG = 207
        const val EXTRA_TARGET_MESSAGE_ID = "target_message_id"
        // ONE pager (rows + hasMoreOlder + loadOlder). The 8-at-a-time
        // experiment is undone: measurement showed the initial load was
        // already fast (82–204ms) — the freeze lives elsewhere — and small
        // pages only cost scrolling interruptions.
        const val PAGE = 60
        const val PAGE_MORE = 60
        private const val MAX_WINDOW = PAGE * 3
        var visibleConvoId: Long = -1L
    }

    private lateinit var binding: ActivityThreadBinding
    private lateinit var repo: Repo
    private lateinit var adapter: MessageAdapter
    private var scroller: DpadScroller? = null

    private var convoId = -1L
    private var convo: ConversationEntity? = null
    private var filteredAccess = false
    private val mediaRouteOwner = java.util.UUID.randomUUID().toString()
    private var rows = ArrayList<MessageRow>()
    /** Unfiltered loaded window, including reaction fallback texts hidden in [rows]. */
    private var loadedRows = ArrayList<MessageRow>()
    /** SQL boundaries before presentation deduplication and reaction hiding. */
    private var windowMessages = emptyList<MessageEntity>()
    /** Hidden reaction message id -> the message it was attached to. */
    private var hiddenTargets = emptyMap<Long, Long>()
    private var hiddenIds = emptySet<Long>()
    private var hasMoreOlder = true
    private var hasMoreNewer = false
    private var loading = false
    private var refreshingTail = false
    private var tailDirty = false
    private var observingChanges = false
    private var initialViewportQueued = false
    private var windowRevision = 0L
    private var publishedWindowPolicy: Pair<Boolean, Boolean>? = null
    private var lastBoundRowStyle: List<Any>? = null
    private var styleRefreshRequested = true
    private var viewportNavigation = 0L
    private val boundaryJumpPress = ThreadBoundaryJumpPress()
    private var pendingRestoredViewport: SavedThreadViewport? = null
    private var composeMode = true
    private data class ResumeComposerFocus(val generation: Long, val navigation: Long)
    private var resumeFocusGeneration = 0L
    private var pausedComposerOwned = false
    private var pendingResumeComposerFocus: ResumeComposerFocus? = null

    private fun cancelResumeComposerFocus() {
        ++resumeFocusGeneration
        pausedComposerOwned = false
        pendingResumeComposerFocus = null
    }

    private fun ownsComposerFocus(): Boolean = composeMode && draftEditable && !submitting &&
        !selecting && convo?.filtered == false && binding.composeInput.isShown &&
        binding.composeInput.isEnabled && binding.composeInput.hasFocus()

    private fun restoreAuthorizedComposerFocus() {
        val ticket = pendingResumeComposerFocus ?: return
        if (ticket.generation != resumeFocusGeneration || ticket.navigation != viewportNavigation ||
            !composeMode || selecting || submitting || !draftEditable || convo?.filtered != false ||
            !binding.composeInput.isShown || !binding.composeInput.isEnabled || isFinishing || isDestroyed) {
            pendingResumeComposerFocus = null
            return
        }
        if (!threadShown || !hasWindowFocus() || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        pendingResumeComposerFocus = null
        // The prior exact input already owned the editor. Do not change the
        // viewport, selection or pending route merely to repair Android focus.
        binding.composeInput.requestFocus()
    }

    private var replySelection: Pair<Int, Int>? = null
    /** staged attachments: (path, mime, displayName) — sent together with the next Send */
    private val pendingAttachments = ArrayList<Triple<String, String, String>>()
    private var submitting = false
    private var stagingJob: kotlinx.coroutines.Job? = null
    private var draftGeneration: Long? = null
    private var draftLoaded = false
    private var draftBaseline: Prefs.StoredDraft? = null
    private val draftLoadMutex = Mutex()
    private var admissionBlocked = false
    private val draftEditable get() = draftLoaded && !admissionBlocked
    private val threadAdmission by lazy { ThreadAdmission(applicationContext, repo) }
    private var composerPolicyBlocked: Boolean? = null
    private var clearText: ClearText? = null
    private val holdToRecord = HoldToRecord(
        this,
        fieldProvider = { binding.composeInput.takeIf { composeMode && draftEditable && !submitting && it.hasFocus() } },
        onDone = { path, mime, name -> addRecordedAttachment(path, mime, name) },
        maxBytes = { VoiceRecordingBudget.available(this, pendingAttachments, binding.composeInput.text.toString()) }
    )

    private var selecting = false
    private val selectedIds = HashSet<Long>()

    private val draftHandler = Handler(Looper.getMainLooper())
    private var draftRunnable: Runnable? = null
    private val bubbleHandler = Handler(Looper.getMainLooper())
    private val hideBubble = Runnable { binding.dateBubble.visibility = View.GONE }

    private lateinit var privacy: ConversationPrivacy

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        privacy = ConversationPrivacy(this, intent.getBooleanExtra(ConversationPrivacy.EXTRA_SECURE_SOURCE, false) ||
            savedInstanceState?.getBoolean(ConversationPrivacy.EXTRA_SECURE_SOURCE) == true)
        cameraCapture.restore(savedInstanceState)
        binding = ActivityThreadBinding.inflate(layoutInflater)
        setContentView(binding.root)
        repo = Repo.get(this)
        convoId = intent.getLongExtra(EXTRA_CONVO_ID, -1L)
        if (convoId <= 0) { finish(); return }
        // Legacy root/direct routes from an older task or PendingIntent must
        // rejoin the one inbox-owned chat rather than stack another copy.
        if (!ChatNavigation.canonical(intent) && !ChatNavigation.inspection(intent)) {
            val route = ChatNavigation.fromIntent(intent)
            lifecycleScope.launch {
                try {
                    if (com.shomer.messages.data.DatabaseRecovery.ready(this@ThreadActivity)) {
                        val c = repo.db.conversations().byId(route.conversation)
                        if (c != null && (!c.hidden || route.secureSource)) {
                            ChatNavigation.open(this@ThreadActivity, route)
                        }
                    }
                } finally { finish() }
            }
            return
        }
        if (savedInstanceState == null && !ChatNavigation.current(intent)) {
            finish()
            return
        }
        ChatNavigation.threadCreated(this)
        filteredAccess = FilteredThreadAccess.consume(convoId, intent.getStringExtra(FilteredThreadAccess.EXTRA))
        intent.removeExtra(FilteredThreadAccess.EXTRA)
        lifecycleScope.launch {
            repo.db.conversations().observeHidden(convoId).collect { privacy.update(it) }
        }
        forwardQueue.connect(applicationContext, repo, convoId)
        pendingRestoredViewport = savedInstanceState?.let { state ->
            readSavedThreadViewport(state, convoId)
        }
        // Store/recover our stable-ID window rather than RecyclerView's transient adapter index.
        binding.msgList.isSaveEnabled = false
        binding.msgList.itemAnimator = null // no removed private preview remains during animation
        observeForwardQueue()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Covers status/part/deletion changes even when no caller pings ChangeBus.
                repo.db.invalidationTrackerFlow("messages", "parts", "elements", "conversations").collect {
                    onDataChanged()
                }
            }
        }


        val lineStep = { (prefs.msgTextSp * resources.displayMetrics.scaledDensity * 3).toInt() }
        binding.msgList.layoutManager =
            BoundedLinearLayoutManager(this, maxStepPx = lineStep).apply { stackFromEnd = true }
        binding.msgList.isFocusable = true
        binding.msgList.addOnScrollListener(object :
            androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: androidx.recyclerview.widget.RecyclerView, newState: Int) {
                if (newState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_DRAGGING) viewportNavigation++
            }

            override fun onScrolled(
                rv: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int
            ) {
                if (dy == 0) return
                val lm = rv.layoutManager as? LinearLayoutManager ?: return
                if (dy < 0 && lm.findFirstVisibleItemPosition() in 0..1) loadOlder()
                if (dy > 0 && lm.findLastVisibleItemPosition() >= rows.lastIndex - 1) loadNewer()
            }
        })
        scroller = DpadScroller(
            binding.msgList,
            subScrollTallItems = true,
            lineStepPx = lineStep,
            onEdge = { down ->
                if (down) {
                    if (hasMoreNewer) {
                        loadNewer()
                    } else if (loading) {
                        // Don't enter the composer while a page is still arriving.
                    } else if (selecting && binding.threadSelectionBar.isShown) {
                        binding.btnSelCancelThread.requestFocus()
                    } else if (!selecting) {
                        enterComposeMode()
                    }
                    true
                } else if (hasMoreOlder) { loadOlder(); true }
                else if (loading) { true }
                else { enterHeader(); true }
            }
        )

        // the top bar is focusable ONLY while deliberately entered via
        // enterHeader(); otherwise a relayout (an image finishing its async
        // decode resizes its row) that recycles the focused row lets the
        // system fall back onto these buttons uninvited
        setHeaderFocusable(false)
        binding.btnBack.setOnClickListener { goBack() }
        binding.unreadChip.setOnClickListener {
            if (hasMoreNewer) requestRoute(-1L, atBox = true)
            else {
                binding.msgList.scrollToPosition((rows.size - 1).coerceAtLeast(0))
                scheduleMarkRead()
            }
        }
        binding.msgList.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: androidx.recyclerview.widget.RecyclerView, newState: Int) {
                if (newState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE) scheduleMarkRead()
            }
            // D-pad scrolling uses scrollBy (no idle event) and a new message
            // appears through a layout pass; both report here (dx=dy=0 after layout)
            override fun onScrolled(rv: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                scheduleMarkRead()
            }
        })
        binding.btnOverflow.setOnClickListener { threadOptions() }
        binding.btnAttach.setOnClickListener {
            AttachOrPaste.open(this, binding.composeInput,
                onAttach = { pickAttachment() },
                onRecord = { recordAudioAttachment() },
                clear = clearText?.entry().orEmpty())
        }
        binding.btnSend.setOnClickListener { send() }
        binding.attachmentRow.setOnClickListener { manageAttachments() }
        binding.attachClear.setOnClickListener { manageAttachments() }
        ThemeUtils.applyFocusHighlightRound(
            binding.btnBack, binding.btnOverflow, binding.btnAttach, binding.btnSend
        )
        // reply field: no focus ring (it never tracked the growing text
        // reliably) — the shaded pill is the field's own visual, and the
        // blinking cursor marks focus
        ThemeUtils.applyRowFocus(binding.attachmentRow)

        binding.composeInput.maxLines = prefs.composeMaxLines
        // notice the system's own paste into the reply box
        com.shomer.messages.util.ClipboardGuard.watch(binding.composeInput)
        binding.composeInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                draftRunnable?.let { draftHandler.removeCallbacks(it) }
                val r = Runnable { saveDraft() }
                draftRunnable = r
                draftHandler.postDelayed(r, 500)
            }
        })

        clearText = ClearText(this, binding.composeInput) { draftEditable && !submitting }
        softkeys = Softkeys(this, binding.softkeyBar)
        applyTopBarSymbols()
        applyComposeButtonLayout()
        attachTouchDateBubble()
        if (prefs.touchMode) {
            // touch phones: focus lands in the box on entry, which popped the
            // keyboard over half the thread. Show it only when the box is
            // actually tapped.
            binding.composeInput.showSoftInputOnFocus = false
            binding.composeInput.setOnClickListener { v ->
                (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                    .showSoftInput(v, 0)
            }
        }
        // the T9 word strip belongs to the phone's keyboard. Show it
        // only while he is typing in the box; hide it the moment focus leaves.
        if (!prefs.touchMode) binding.composeInput.showSoftInputOnFocus = false
        // hold-to-record sees OK first; a short OK goes on to the keyboard
        binding.composeInput.preImeKeyHandler = { e ->
            holdToRecord.claimPreIme(e) && (dispatchKeyEvent(e) || true)
        }
        binding.composeInput.setOnFocusChangeListener { v, has ->
            if (!has) holdToRecord.cancel()
            updateSendHint(); updateCharCounter()
            if (has) {
                setCompact(false)
            } else {
                val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                try {
                    imm.hideSoftInputFromWindow(v.windowToken, 0)
                    // ends the half-typed T9 word cleanly (no stray underline)
                    imm.restartInput(v)
                } catch (_: Exception) {}
            }
        }
        binding.composeInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                updateCharCounter()
                // typing again: let the keyboard (and its T9 strip) come back
                if (!prefs.touchMode && binding.composeInput.hasFocus()) {
                    try {
                        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                            .showSoftInput(binding.composeInput, 0)
                    } catch (_: Exception) {}
                }
            }
        })
        // Do not materialize a private historical draft before the read
        // projection is ready; a code-only thread is not a compose surface.
        binding.composeBar.visibility = View.GONE
        updateSendHint()
        updateSoftkeys()

        lifecycleScope.launch {
            if (!com.shomer.messages.data.DatabaseRecovery.ready(this@ThreadActivity)) { finish(); return@launch }
            convo = repo.db.conversations().byId(convoId)
            val c = convo ?: run { finish(); return@launch }
            if (!canViewFilteredThread(c)) return@launch
            applyComposerPolicy(c)
            binding.threadTitle.text = c.displayTitle()
            binding.threadSubtitle.text =
                if (c.isGroup) getString(
                    if (c.groupMode == GroupMode.GROUP_MMS) R.string.subtitle_group
                    else R.string.subtitle_broadcast
                )
                else if (com.shomer.messages.data.NotesChat.isNotes(c)) getString(R.string.notes_subtitle)
                else c.addressList().firstOrNull() ?: ""
            updateNotifStatusIcon(c)
            adapter = MessageAdapter(
                isGroup = c.isGroup,
                onPress = { pressMessage(it) },
                onHold = { holdMessage(it) },
                isSelected = { id -> selecting && id in selectedIds },
                backdropColor = { currentBackdropColor() }
            )
            binding.msgList.adapter = adapter
            applyChatBackground()
            // shared/forwarded content means the user wants to send: open at the box
            val shareToken = intent.getStringExtra(ThreadShareHandoff.EXTRA_TOKEN)
            val hadShared = shareToken != null
            intent.removeExtra(ThreadShareHandoff.EXTRA_TOKEN)
            if (hadShared && !c.filtered) applySharedContent(c, shareToken)
            else if (hadShared) DsmsToast.makeText(this@ThreadActivity, R.string.send_chat_filtered, Toast.LENGTH_LONG).show()

            // find the first unread BEFORE anything can mark it read,
            // so the "New messages" line and the landing spot are right.
            val firstUnread = repo.db.messages().firstUnreadId(convoId) ?: -1L
            adapter.newDividerMessageId = firstUnread
            val target = intent.getLongExtra(EXTRA_TARGET_MESSAGE_ID, -1L)
            val saved = pendingRestoredViewport
            initialViewportQueued = true
            when {
                // The same launch Intent is delivered again on recreation. A fresh
                // explicit target gets priority only in a fresh Activity, not here.
                saved != null && !hadShared -> restoreViewport(saved)
                target > 0 -> loadAround(target, explicit = true)
                // unread waiting: land on the first one (top of the screen),
                // loading the page around it even in a very long thread
                firstUnread > 0 && !hadShared && !intent.getBooleanExtra(EXTRA_AT_BOX, false) -> loadAround(firstUnread)
                else -> loadLatest(focusBottom = true)
            }
            scheduleMarkRead()
        }
    }

    internal fun navigationConversation(): Long = convoId

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val route = ChatNavigation.fromIntent(intent)
        // Never retarget a live editor to a different identity. A different
        // chat always enters through Main with a new editor owner.
        if (route.conversation != convoId || !ChatNavigation.canonical(intent) ||
            !ChatNavigation.current(intent)) return
        if (route.secureSource) privacy.update(true)
        if (route.targetMessage > 0 || route.atBox || route.shareToken != null) cancelResumeComposerFocus()
        if (route.shareToken != null) {
            val c = convo
            if (c != null && !c.filtered) applySharedContent(c, route.shareToken)
            else if (c == null) {
                // The initial coroutine will consume the latest private
                // share token after its destination projection is available.
                setIntent(intent)
            }
        }
        if (route.targetMessage > 0 || route.atBox) {
            if (!initialViewportQueued) setIntent(intent)
            else requestRoute(route.targetMessage, route.atBox)
        }
    }

    override fun onStart() {
        observingChanges = true
        super.onStart()
    }

    override fun onStop() {
        super.onStop()
        observingChanges = false
        // Revalidate a resumed window against current filter settings before
        // rendering cached rows that could now be code-only or invisible.
        binding.msgList.visibility = View.INVISIBLE
        if (filteredAccess && convo?.let { it.filtered && !it.walled } == true) {
            filteredAccess = false
            finish()
        }
    }

    /** Bell-off / mute / vibrate-only badge on the thread bar. Priority:
     *  notifications blocked > muted > vibrate-only. */
    private fun updateNotifStatusIcon(c: ConversationEntity) {
        if (c.isGroup) {
            binding.iconGroupModeThread.setImageResource(
                if (c.groupMode == GroupMode.GROUP_MMS) R.drawable.ic_group_mms
                else R.drawable.ic_broadcast
            )
            binding.iconGroupModeThread.visibility = View.VISIBLE
        } else {
            binding.iconGroupModeThread.visibility = View.GONE
        }
        binding.iconPinThread.visibility = if (c.pinned) View.VISIBLE else View.GONE
        // these states are mutually exclusive in practice — a blocked number
        // has no notification to mute, a muted thread can't vibrate — so show
        // exactly one, strongest first
        val icon = ConvoStatusIcon.forConversation(this, c)
        if (icon == 0) {
            binding.threadNotifIcon.visibility = View.GONE
        } else {
            binding.threadNotifIcon.setImageResource(icon)
            binding.threadNotifIcon.visibility = View.VISIBLE
        }
    }

    override fun onResume() {
        super.onResume()
        visibleConvoId = convoId
        // Hiding the compose bar while checking fresh policy can evict its
        // input focus. Only a genuinely owned pre-pause editor may get it back.
        val restoreComposer = pausedComposerOwned
        cancelResumeComposerFocus()
        val focusTicket = if (restoreComposer) ResumeComposerFocus(resumeFocusGeneration, viewportNavigation) else null
        // the mute / blocked / vibrate state can be changed from the list or
        // this thread's own menu — re-read it so the top-bar badge is current
        binding.composeBar.visibility = View.GONE
        lifecycleScope.launch {
            if (!com.shomer.messages.data.DatabaseRecovery.ready(this@ThreadActivity)) return@launch
            repo.db.conversations().byId(convoId)?.let {
                convo = it
                if (!canViewFilteredThread(it)) return@launch
                applyComposerPolicy(it)
                updateNotifStatusIcon(it)
                if (focusTicket != null && !it.filtered && convo?.filtered == false && draftEditable &&
                    focusTicket.generation == resumeFocusGeneration && focusTicket.navigation == viewportNavigation) {
                    pendingResumeComposerFocus = focusTicket
                    restoreAuthorizedComposerFocus()
                    binding.root.post { restoreAuthorizedComposerFocus() }
                }
            }
        }
        applyTopBarSymbols()
        applyComposeButtonLayout()
        updateSoftkeys()
        threadShown = true
        scheduleMarkRead()
        // color / style / thumbnail settings can change while a settings screen
        // was on top; rebind so they take effect on return without reopening
        if (::adapter.isInitialized) {
            applyChatBackground()
            // Style changes request one fresh authorized rebind, not a cached
            // raw-body rebind or an all-row bind on each Room invalidation.
        }
    }

    override fun onPause() {
        val ownedComposer = ownsComposerFocus()
        cancelResumeComposerFocus()
        pausedComposerOwned = ownedComposer
        boundaryJumpPress.cancel()
        viewportNavigation++
        holdToRecord.cancel()
        scroller?.cancelPendingFocus()
        threadShown = false
        binding.msgList.removeCallbacks(markReadSoon)
        super.onPause()
        visibleConvoId = -1L
        saveDraft()
    }

    /** Floating date label shown while fast-scrolling with a held D-pad. */
    /** Touch scrolling shows the same date bubble the D-pad hold-scroll uses.
     *  Attached once from onCreate. */
    private fun attachTouchDateBubble() {
        binding.msgList.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            private var touching = false
            override fun onScrollStateChanged(rv: androidx.recyclerview.widget.RecyclerView, state: Int) {
                if (state == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_DRAGGING) touching = true
                if (state == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE) {
                    touching = false
                    binding.dateBubble.removeCallbacks(hideBubble)
                    binding.dateBubble.postDelayed(hideBubble, 600)
                }
            }
            override fun onScrolled(rv: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                if (touching || rv.scrollState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_SETTLING) {
                    showDateBubble()
                }
            }
        })
    }

    private fun showDateBubble() {
        // D-pad scrolling has a focused row; touch flings do NOT — the old
        // focusedChild-or-return meant the bubble could never appear for
        // touch (field report). Fall back to the first visible row.
        val pos = binding.msgList.focusedChild
            ?.let { binding.msgList.getChildAdapterPosition(it) }
            ?.takeIf { it >= 0 }
            ?: (binding.msgList.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager)
                ?.findFirstVisibleItemPosition()?.takeIf { it >= 0 }
            ?: return
        val row = rows.getOrNull(pos) ?: return
        binding.dateBubble.text = Formatters.listStamp(row.msg.date)
        binding.dateBubble.visibility = View.VISIBLE
        bubbleHandler.removeCallbacks(hideBubble)
        bubbleHandler.postDelayed(hideBubble, 700)
    }

    // ============================== bulk selection ==============================

    private fun enterSelection(first: MessageRow) {
        cancelResumeComposerFocus()
        selecting = true
        selectedIds.clear()
        selectedIds.add(first.msg.id)
        adapter.notifyDataSetChanged()
        updateSelectionUi()
        // the softkey bar already offers Cancel/Select/Delete — the button bar is
        // only for phones without it (touch or D-pad-only)
        val showBar = softkeys?.shouldShow() != true
        binding.threadSelectionBar.visibility = if (showBar) View.VISIBLE else View.GONE
        binding.composeBar.visibility = View.GONE
        binding.btnSelCancelThread.setOnClickListener { exitSelection() }
        binding.btnSelDeleteThread.setOnClickListener { deleteSelected() }
    }

    /** Long-press while selecting (touch users): the actions as a dialog. */
    private fun selectionActionsDialog() {
        val n = selectedIds.size
        DsmsAlertBuilder(this)
            .setCustomTitle(Dialogs.title(this, getString(R.string.n_selected, n)))
            .setItems(arrayOf(
                getString(R.string.forward_n, n),
                getString(R.string.copy_n, n),
                getString(R.string.delete_n, n),
                getString(R.string.cancel_selection)
            )) { _, which ->
                when (which) {
                    0 -> forwardSelected()
                    1 -> copySelected()
                    2 -> deleteSelected()
                    3 -> exitSelection()
                }
            }
            .show()
    }

    private var selectionAction: kotlinx.coroutines.Job? = null

    /** Selection belongs to stable IDs, including rows outside the paged window. */
    private fun withCurrentSelection(withParts: Boolean, use: (List<MessageRow>) -> Unit) {
        if (selectionAction?.isActive == true || !selecting || selectedIds.isEmpty()) return
        val ids = selectedIds.toSet()
        selectionAction = lifecycleScope.launch {
            val selected = repo.db.withTransaction {
                val records = ids.toList().chunked(200).flatMap {
                    repo.db.messages().visibleByIds(convoId, it)
                }.filter { it.address != MessageRow.SYSTEM_ADDRESS }
                    .sortedWith(compareBy({ it.date }, { it.id }))
                if (withParts) records.chunked(200).flatMap { buildRows(it, deduplicate = false) }
                else records.map { MessageRow(it, emptyList(), emptyList(), it.address) }
            }
            if (isFinishing || !selecting || selectedIds != ids ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
            if (selected.size != ids.size) {
                selectedIds.retainAll(selected.map { it.msg.id }.toSet())
                if (selectedIds.isEmpty()) exitSelection() else updateSelectionUi()
                DsmsToast.makeText(this@ThreadActivity, R.string.thread_message_unavailable, Toast.LENGTH_SHORT).show()
                return@launch
            }
            use(selected)
        }
    }

    /** Copy the text of all selected messages, oldest first, one per paragraph. */
    private fun copySelected() = withCurrentSelection(withParts = false) { selected ->
        val text = selected.map { it.msg.body.trim() }
            .filter { it.isNotEmpty() }.joinToString("\n\n")
        if (text.isEmpty()) {
            DsmsToast.makeText(this, R.string.nothing_to_copy, Toast.LENGTH_SHORT).show()
        } else {
            ElementActions.copy(this, text)
            exitSelection()
        }
    }

    /** Forward all selected messages (text + attachments), oldest first. */
    private fun forwardSelected() = withCurrentSelection(withParts = true) { picked ->
        ChatTargetPicker.show(
            this, getString(R.string.forward_n, picked.size),
            onNew = { forwardManyToNew(picked) },
            onPickMany = { chats -> forwardToChats(picked, chats, exit = true) },
        ) { chat -> forwardToChats(picked, listOf(chat), exit = true) }
    }

    private class ForwardTooLarge : java.io.IOException()

    private suspend fun copyParts(
        parts: List<com.shomer.messages.data.PartEntity>,
        forwardToken: String
    ): List<Triple<String, String, String>> = withContext(kotlinx.coroutines.Dispatchers.IO) {
        val files = ArrayList<Triple<String, String, String>>()
        try {
            if (parts.size > com.shomer.messages.util.AttachLimits.MAX_ITEMS) {
                throw ForwardTooLarge()
            }
            var remaining = ForwardHandoff.MAX_PART_BYTES
            for ((index, part) in parts.withIndex()) {
                if (remaining <= 0L || part.size > remaining) throw ForwardTooLarge()
                val copy = ForwardHandoff.part(this@ThreadActivity, forwardToken, index)
                if (!copy.createNewFile()) throw java.io.IOException("forward part already exists")
                val size = try {
                    copy.outputStream().use { output ->
                        val bounded = ForwardHandoff.boundedOutput(output, remaining) { ForwardTooLarge() }
                        repo.writeCompleteAttachment(part, bounded)
                    }
                } catch (e: Throwable) {
                    copy.delete()
                    throw e
                }
                if (!com.shomer.messages.util.AttachLimits.fits(this@ThreadActivity, files, part.mimeType, size)
                ) {
                    copy.delete()
                    throw ForwardTooLarge()
                }
                remaining -= size
                files.add(Triple(copy.absolutePath, part.mimeType, part.fileName))
            }
            files
        } catch (e: Throwable) {
            files.forEach { File(it.first).delete() }
            throw e
        }
    }

    private fun reportForwardFailure(e: Exception) {
        val res = when (e) {
            is com.shomer.messages.data.MissingMessageAttachment -> R.string.forward_missing_attachment
            is ForwardTooLarge -> R.string.forward_attachments_too_large
            is ForwardHandoff.TooLarge -> R.string.forward_text_too_large
            else -> R.string.forward_not_queued
        }
        com.shomer.messages.ui.DsmsToast.makeText(this, res, Toast.LENGTH_LONG).show()
    }

    private suspend fun currentForwardSource(row: MessageRow): MessageRow {
        val current = repo.db.messages().visibleById(row.msg.convoId, row.msg.id)
            ?: throw com.shomer.messages.data.MissingMessageAttachment()
        if (current.mmsIncomplete || current.deletedAt != null || current.blockedByKeyword || current.convoId != row.msg.convoId ||
            current.body != row.msg.body
        ) throw com.shomer.messages.data.MissingMessageAttachment()
        val parts = repo.db.parts().visibleByMessages(listOf(current.id))
        // If the visible row had an attachment that is no longer registered,
        // don't fall back to a body-only send or misrepresent an MMS stub.
        if (row.parts.any { expected -> parts.none { it.id == expected.id } } ||
            (parts.isEmpty() && com.shomer.messages.data.MmsStub.isStub(current.body))
        ) throw com.shomer.messages.data.MissingMessageAttachment()
        return row.copy(msg = current, parts = parts)
    }

    private val forwardQueue by lazy { ViewModelProvider(this)[ForwardQueueModel::class.java] }

    private fun forwardToChats(picked: List<MessageRow>, destinations: List<ConversationEntity>, exit: Boolean) {
        if (picked.size.toLong() * destinations.size > 2_000) {
            com.shomer.messages.ui.DsmsToast.makeText(this, R.string.forward_batch_limit, Toast.LENGTH_LONG).show()
            return
        }
        forwardQueue.start(picked, destinations, fromSelection = exit)
    }

    private fun observeForwardQueue() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                var dialog: AlertDialog? = null
                try {
                    forwardQueue.state.collect { state ->
                        dialog?.dismiss()
                        if (state != null) {
                            val results = state.results
                            dialog = if (state.storageFailed) {
                                DsmsAlertBuilder(this@ThreadActivity)
                                    .setTitle(R.string.forward_results_title)
                                    .setMessage(R.string.forward_ledger_unavailable)
                                    .setPositiveButton(android.R.string.ok) { _, _ -> forwardQueue.finish() }
                                    .setOnCancelListener { forwardQueue.finish() }.show()
                            } else if (results == null) {
                                DsmsAlertBuilder(this@ThreadActivity)
                                    .setTitle(R.string.forward_queueing_title)
                                    .setCancelable(false).show()
                            } else {
                                if (state.fromSelection && selecting) exitSelection()
                                val builder = DsmsAlertBuilder(this@ThreadActivity)
                                    .setTitle(R.string.forward_results_title)
                                    .setMessage(forwardResultText(state, results))
                                    .setPositiveButton(android.R.string.ok) { _, _ -> forwardQueue.finish() }
                                    .setOnCancelListener { forwardQueue.finish() }
                                if (results.any { it.mayRetry }) {
                                    builder.setNeutralButton(R.string.forward_result_retry) { _, _ ->
                                        forwardQueue.retryRejected()
                                    }
                                }
                                builder.show()
                            }
                        }
                    }
                } finally {
                    dialog?.dismiss()
                }
            }
        }
    }

    private fun forwardResultText(state: ForwardQueueModel.Snapshot, results: List<ForwardResult>): String {
        val accepted = results.count { it.queuedId != null }
        val byChat = results.groupBy { it.job.chatId }
        val position = state.rows.mapIndexed { index, row -> row to index + 1 }.toMap()
        return buildString {
            append(getString(R.string.forward_result_summary, accepted, results.size))
            for (chat in state.chats) {
                val items = byChat[chat.id].orEmpty()
                append("\n\n")
                append(getString(R.string.forward_result_chat, chat.title,
                    items.count { it.queuedId != null }, items.size))
                if (items.size > 1 || items.any { it.queuedId == null }) {
                    for (item in items) {
                        val detail = when (item.rejection) {
                            null -> R.string.forward_result_accepted
                            ForwardRejection.UNAVAILABLE -> R.string.forward_result_unavailable
                            ForwardRejection.ATTACHMENT_LIMIT -> R.string.forward_attachments_too_large
                            ForwardRejection.NOT_QUEUED -> R.string.forward_result_not_queued
                            ForwardRejection.QUEUE_UNKNOWN -> R.string.forward_result_queue_unknown
                        }
                        append("\n")
                        append(getString(R.string.forward_result_item, position.getValue(item.job.messageId),
                            getString(detail)))
                    }
                }
            }
        }
    }

    /** Open a complete staged forward, or do not open a composer at all. */
    private fun forwardManyToNew(picked: List<MessageRow>, exit: Boolean = true) {
        lifecycleScope.launch {
            val token = ForwardHandoff.newToken()
            var launched = false
            try {
                val sources = picked.map { currentForwardSource(it) }
                val text = buildString { sources.forEach { ForwardHandoff.appendBody(this, it.msg.body) } }
                val atts = copyParts(sources.flatMap { it.parts }, token)
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    ForwardHandoff.stage(applicationContext, token, ForwardHandoff.State(text, atts))
                }
                startActivity(Intent(this@ThreadActivity, ComposeActivity::class.java)
                    .putExtra(ForwardHandoff.EXTRA_TOKEN, token))
                launched = true
                if (exit) exitSelection()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                reportForwardFailure(e)
            } finally {
                if (!launched) withContext(kotlinx.coroutines.NonCancellable + kotlinx.coroutines.Dispatchers.IO) {
                    ForwardHandoff.abandon(applicationContext, token,
                        (0 until com.shomer.messages.util.AttachLimits.MAX_ITEMS).map { ForwardHandoff.part(this@ThreadActivity, token, it) })
                }
            }
        }
    }

    private fun toggleSelected(row: MessageRow) {
        val id = row.msg.id
        if (!selectedIds.remove(id)) selectedIds.add(id)
        val pos = rows.indexOfFirst { it.msg.id == id }
        if (pos >= 0) adapter.notifyItemChanged(pos)
        updateSelectionUi()
    }

    private fun exitSelection() {
        selecting = false
        selectedIds.clear()
        adapter.notifyDataSetChanged()
        binding.threadSelectionBar.visibility = View.GONE
        binding.composeBar.visibility = View.VISIBLE
        binding.threadSubtitle.text = convo?.let { c ->
            if (c.isGroup) getString(
                if (c.groupMode == GroupMode.GROUP_MMS) R.string.subtitle_group
                else R.string.subtitle_broadcast
            )
            else if (com.shomer.messages.data.NotesChat.isNotes(c)) getString(R.string.notes_subtitle)
            else c.addressList().firstOrNull() ?: ""
        } ?: ""
        updateSoftkeys()
    }

    private fun updateSelectionUi() {
        binding.threadSubtitle.text = getString(R.string.n_selected, selectedIds.size)
        binding.btnSelDeleteThread.text = getString(R.string.delete_n, selectedIds.size)
        softkeys?.set(
            getString(R.string.softkey_options), getString(R.string.softkey_select),
            getString(R.string.delete),
            // Options: Forward / Copy / Delete / Cancel (BACK still cancels)
            onLeft = { selectionActionsDialog() },
            onCenter = { binding.msgList.focusedChild?.performClick() },
            onRight = { deleteSelected() },
            onMenu = { selectionActionsDialog() }
        )
    }

    private fun deleteSelected() = withCurrentSelection(withParts = false) { selected ->
        val lockedCount = selected.count { it.msg.locked }
        val ids = selected.map { it.msg.id }
        if (lockedCount > 0) {
            DsmsAlertBuilder(this@ThreadActivity).destructive()
                .setMessage(getString(R.string.delete_selected_locked, ids.size, lockedCount))
                .setPositiveButton(R.string.delete_all) { _, _ ->
                    lifecycleScope.launch { if (repo.deleteMessages(ids, includeLocked = true)) exitSelection() }
                }
                .setNeutralButton(R.string.keep_locked) { _, _ ->
                    lifecycleScope.launch { if (repo.deleteMessages(ids, includeLocked = false)) exitSelection() }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        } else {
            DsmsAlertBuilder(this@ThreadActivity).destructive()
                .setMessage(getString(R.string.delete_selected_confirm, ids.size))
                .setPositiveButton(R.string.delete) { _, _ ->
                    // A lock added since the confirmation appeared must not be bypassed.
                    lifecycleScope.launch { if (repo.deleteMessages(ids, includeLocked = false)) exitSelection() }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private var readRefreshRunning = false
    private var readRefreshAgain = false

    /** Debounced after settled layout; a sliver or a jump must not mark an unseen prefix read. */
    private fun markRead() {
        if (!::adapter.isInitialized || !threadShown || !hasWindowFocus()) return
        if (readRefreshRunning) { readRefreshAgain = true; return }
        val list = binding.msgList
        if (!list.isShown || list.isComputingLayout || list.hasPendingAdapterUpdates()) return
        val top = list.paddingTop
        val bottom = list.height - list.paddingBottom
        if (bottom <= top) return
        val visibleParents = buildMap<Long, Boolean> {
            for (i in 0 until list.childCount) {
                val child = list.getChildAt(i)
                if (!child.isShown || child.height <= 0) continue
                if (!com.shomer.messages.util.ReadMarking.isMeaningfullyVisible(child.top, child.bottom, top, bottom)) continue
                val holder = list.getChildViewHolder(child)
                val row = rows.getOrNull(holder.bindingAdapterPosition) ?: continue
                if (holder.itemId == row.msg.id && !row.isSystemLine) put(row.msg.id, row.msg.isMine)
            }
        }
        val visible = visibleParents.filterValues { !it }.keys
        val unseenIncoming = loadedRows.asSequence().filter { !it.msg.isMine }.map { it.msg.id }.toHashSet()
        val exactIds = com.shomer.messages.util.ReadMarking.exactIncoming(
            visible, visibleParents.keys, hiddenTargets, unseenIncoming).toList()
        val cid = convoId
        val app = applicationContext
        readRefreshRunning = true
        lifecycleScope.launch {
            try {
                val left = repo.scope.async {
                    val msgs = repo.db.messages()
                    val changed = repo.markExactIncomingRead(cid, exactIds)
                    if (changed > 0) {
                        runCatching { repo.sendPendingReadRecs(cid, visible) }
                        repo.refreshConversation(cid)
                        ChangeBus.ping()
                    }
                    if (changed > 0) NotificationHelper.afterShadeRead(app, cid)
                    msgs.unreadCount(cid)
                }.await()
                if (!threadShown) return@launch
                binding.unreadChip.text = left.toString()
                binding.unreadChip.visibility = if (left > 0) View.VISIBLE else View.GONE
            } finally {
                readRefreshRunning = false
                if (readRefreshAgain) {
                    readRefreshAgain = false
                    scheduleMarkRead()
                }
            }
        }
    }

    // ---------------- compact bars while scrolling ----------------
    private var compact = false

    /** Scrolling the messages: slimmer top bar (no subtitle) and compose bar
     *  (no + / send buttons, tighter padding) so more messages fit. Back in
     *  the box: full size. Only touches views when the state changes. */
    private fun setCompact(on: Boolean) {
        if (on == compact || !::binding.isInitialized) return
        compact = on
        val d = resources.displayMetrics.density
        val px = { v: Int -> (v * d).toInt() }
        (binding.threadTitle.parent?.parent as? View)?.minimumHeight = px(if (on) 26 else 36)
        if (!selecting) binding.threadSubtitle.visibility = if (on) View.GONE else View.VISIBLE
        binding.composeBar.setPaddingRelative(px(4), px(if (on) 1 else 3), px(4), px(if (on) 1 else 3))
        binding.composeInput.setPaddingRelative(px(12), px(if (on) 3 else 8), px(12), px(if (on) 3 else 8))
        if (on) {
            binding.btnAttach.visibility = View.GONE
            binding.btnSend.visibility = View.GONE
        } else {
            applyComposeButtonLayout()
        }
    }

    /** True between onResume and onPause: only then does looking count as reading. */
    private var threadShown = false

    private val markReadSoon = Runnable { markRead() }

    /** Mark after the list has settled (layout done), debounced. */
    private fun scheduleMarkRead() {
        if (!::binding.isInitialized || !threadShown) return
        binding.msgList.removeCallbacks(markReadSoon)
        binding.msgList.postDelayed(markReadSoon, 150)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(ConversationPrivacy.EXTRA_SECURE_SOURCE, privacy.hasPrivateHistory())
        cameraCapture.save(outState)
        saveDraft()
        val viewport = currentViewport()
        val anchor = windowMessages.firstOrNull { it.id == viewport.viewportId }
        val saved = pendingRestoredViewport ?: anchor?.let {
            SavedThreadViewport(convoId, it.id, it.date, viewport.offset, !composeMode)
        }
        if (saved != null) writeSavedThreadViewport(outState, saved)
        super.onSaveInstanceState(outState)
    }

    private fun canViewFilteredThread(c: ConversationEntity): Boolean {
        // Revoke an already published projection synchronously as soon as a
        // different visibility policy is observed. Composer/diff/DB work below
        // may suspend; old body/attachment buttons must not remain actionable.
        val livePolicy = c.filtered to c.walled
        if (publishedWindowPolicy?.let { it != livePolicy } == true) {
            cancelResumeComposerFocus()
            publishedWindowPolicy = null
            binding.msgList.visibility = View.INVISIBLE
            binding.emptyLabel.visibility = View.GONE
            viewportNavigation++
            windowRevision++
            pendingRoute = null
            boundaryJumpPress.cancel()
            scroller?.cancelPendingFocus()
            binding.msgList.removeCallbacks(markReadSoon)
            selectionAction?.cancel()
            if (selecting) exitSelection()
            pendingRecovery = emptyList()
            // The one already running recovery observes empty rows and will
            // no longer bind; keep its ownership until it finishes.
            windowMessages = emptyList()
            rows = ArrayList()
            loadedRows = ArrayList()
            hiddenTargets = emptyMap()
            hiddenIds = emptySet()
            if (::adapter.isInitialized) {
                adapter.rows = rows
                adapter.notifyDataSetChanged()
            }
            binding.composeBar.visibility = View.GONE
            tailDirty = true
        }
        if (c.filtered && !c.walled && filteredAccess) privacy.update(true)
        if (!c.filtered || c.walled || filteredAccess) return true
        binding.msgList.visibility = View.INVISIBLE
        binding.composeBar.visibility = View.GONE
        DsmsToast.makeText(this, R.string.send_chat_filtered, Toast.LENGTH_SHORT).show()
        finish()
        return false
    }

    private suspend fun applyComposerPolicy(c: ConversationEntity) {
        val changed = composerPolicyBlocked != c.filtered
        composerPolicyBlocked = c.filtered
        if (c.filtered) {
            cancelResumeComposerFocus()
            if (changed && draftLoaded && !submitting) saveDraft()
            holdToRecord.cancel()
            composeMode = false
            binding.composeBar.visibility = View.GONE
            updateSoftkeys()
            return
        }
        draftLoadMutex.withLock {
            if (!draftLoaded) {
                val (resolved, stored) = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val result = threadAdmission.recover(convoId)
                    result to prefs.storedDraft(convoId)
                }
                if (isFinishing || isDestroyed || convo?.filtered != false) return
                admissionBlocked = !resolved.editable
                installThreadDraft(stored)
                if (admissionBlocked) DsmsToast.makeText(this, R.string.compose_admission_unknown, Toast.LENGTH_LONG).show()
            }
        }
        if (convo?.filtered != false) return
        binding.composeInput.isEnabled = draftEditable && !submitting
        binding.btnSend.isEnabled = draftEditable && !submitting
        binding.btnAttach.isEnabled = draftEditable && !submitting
        binding.composeBar.visibility = View.VISIBLE
        updateSendHint()
        updateSoftkeys()
    }

    private fun installThreadDraft(stored: Prefs.StoredDraft) {
        draftGeneration = stored.generation
        draftBaseline = stored
        binding.composeInput.setText(stored.text)
        binding.composeInput.setSelection(stored.start, stored.end)
        pendingAttachments.clear()
        pendingAttachments.addAll(DraftPrompt.decode(stored.attachments))
        updateAttachmentChip()
        draftLoaded = true
    }

    private fun liveDraft(expected: Prefs.StoredDraft,
                          attachments: List<Triple<String, String, String>> = pendingAttachments.toList()): Prefs.StoredDraft {
        val input = binding.composeInput
        val text = input.text?.toString().orEmpty()
        return expected.copy(text = text, attachments = DraftPrompt.encode(attachments),
            start = input.selectionStart.coerceIn(0, text.length), end = input.selectionEnd.coerceIn(0, text.length))
    }

    private fun saveDraft(durable: Boolean = false): Boolean {
        if (!draftEditable || submitting) return !submitting
        val expected = draftBaseline ?: return false
        val next = liveDraft(expected)
        if (!prefs.saveThreadDraft(convoId, expected, next, durable)) return false
        draftBaseline = next
        repo.scope.launch { repo.refreshDraftPreview(convoId) }
        return true
    }

    /** Route replacement cannot silently drop an uncommitted attachment or overwrite
     * a newer editor; a held admission already owns its checkpoint. */
    internal fun prepareForNavigation(): Boolean {
        if (submitting || stagingJob?.isActive == true) return false
        val saved = saveDraft(durable = true)
        if (!saved) DsmsToast.makeText(this, R.string.compose_admission_unknown, Toast.LENGTH_LONG).show()
        return saved
    }

    private fun hasUnsent() = !binding.composeInput.text.isNullOrBlank() || pendingAttachments.isNotEmpty()

    private fun discardDraft() {
        if (submitting || !draftEditable) return
        draftRunnable?.let { draftHandler.removeCallbacks(it) }
        val abandoned = pendingAttachments.map { it.first }
        binding.composeInput.setText("")
        clearAttachments(deleteFiles = false)
        if (!saveDraft(durable = true)) {
            // User explicitly chose to discard this editor; never replace a
            // newer stored editor. Reload it instead and retain its custody.
            installThreadDraft(prefs.storedDraft(convoId))
        }
        repo.releaseDraftParts(abandoned)
    }

    private fun saveDraftAndExit() {
        saveDraft(); goBack()
    }

    // ============================== loading ==============================

    private suspend fun buildRows(messages0: List<MessageEntity>, deduplicate: Boolean = true): List<MessageRow> {
        val c = convo ?: return emptyList()
        return ThreadSnapshotReader.read(repo.db, c, messages0, deduplicate)
    }

    /** Pure display projection. Never changes the screen from a worker. */
    private data class DisplayWindow(
        val rows: ArrayList<MessageRow>, val targets: Map<Long, Long>, val hidden: Set<Long>
    )

    private fun displayFrom(raw: List<MessageRow>, reactions: Boolean): DisplayWindow {
        if (raw.isEmpty() || !reactions) {
            return DisplayWindow(ArrayList(raw.map { if (it.reactions.isEmpty()) it else it.copy(reactions = emptyList()) }),
                emptyMap(), emptySet())
        }
        val result = MessageReactions.resolve(raw.map { it.toReactionItem() })
        val hidden = result.hidden.map { it.id }.toSet()
        val targets = result.targets.entries.associate { it.key.id to it.value.id }
        val displayed = ArrayList(raw.mapNotNull { row ->
            if (row.msg.id in hidden) null
            else {
                val rx = result.reactions[MessageReactions.Key(row.msg.id)].orEmpty()
                if (rx == row.reactions) row else row.copy(reactions = rx)
            }
        })
        return DisplayWindow(displayed, targets, hidden)
    }

    // One active lazy cache recovery, one latest waiting window. Never use the
    // attachment mutex from a Room transaction or block publishing text on it.
    private var recoveryJob: Job? = null
    private var pendingRecovery = emptyList<com.shomer.messages.data.PartEntity>()
    private val recoveryAttempt = LinkedHashMap<com.shomer.messages.data.PartEntity, Long>()

    private fun recoverVisibleParts(raw: List<MessageRow>) {
        val now = android.os.SystemClock.elapsedRealtime()
        val wanted = raw.asReversed().asSequence()
            .filter { it.msg.isMms && !it.msg.isMine && !it.msg.mmsIncomplete }
            .flatMap { it.parts.asSequence() }.distinct()
            .filter { part -> recoveryAttempt[part]?.let { now - it in 0 until 10_000L } != true }
            .take(256).toList()
        pendingRecovery = wanted
        if (wanted.isEmpty() || recoveryJob?.isActive == true) return
        recoveryJob = lifecycleScope.launch {
            try {
                while (observingChanges && pendingRecovery.isNotEmpty()) {
                    val next = pendingRecovery
                    pendingRecovery = emptyList()
                    for (part in next) {
                        if (!observingChanges || isFinishing || isDestroyed) break
                        if (loadedRows.none { it.msg.id == part.messageId && part in it.parts }) continue
                        recoveryAttempt[part] = android.os.SystemClock.elapsedRealtime()
                        while (recoveryAttempt.size > 512) recoveryAttempt.remove(recoveryAttempt.keys.first())
                        val restored = try { repo.restoreIncomingMmsCopies(listOf(part)) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { false }
                        if (restored && observingChanges && ::adapter.isInitialized) {
                            val pos = rows.indexOfFirst { it.msg.id == part.messageId && part in it.parts }
                            if (pos >= 0) adapter.notifyItemChanged(pos)
                        }
                    }
                }
            } finally { recoveryJob = null }
        }
    }

    /** Opened straight into this thread (notification, dialer)? Back should
     *  land on the conversation list, not exit the app. */
    private fun goBack() {
        if (!prepareForNavigation()) {
            DsmsToast.makeText(this, R.string.chat_navigation_busy, Toast.LENGTH_SHORT).show()
            return
        }
        viewportNavigation++
        scroller?.cancelPendingFocus()
        if (isTaskRoot) {
            startActivity(Intent(this, MainActivity::class.java))
        }
        finish()
    }

    override fun onBackPressed() {
        goBack()
    }

    private data class PreparedWindow(
        val messages: List<MessageEntity>,
        val rows: List<MessageRow>,
        val before: Int,
        val after: Int,
        val policy: Pair<Boolean,Boolean>
    )

    /** Called in a Room transaction: membership, content and extent reflect one snapshot. */
    private suspend fun prepareWindow(messages: List<MessageEntity>): PreparedWindow {
        check(messages.size <= MAX_WINDOW)
        val first = messages.firstOrNull()
        val last = messages.lastOrNull()
        val dao = repo.db.messages()
        val projectedConvo = repo.db.conversations().byId(convoId) ?: error("Conversation unavailable")
        return PreparedWindow(
            messages, ThreadSnapshotReader.read(repo.db, projectedConvo, messages),
            if (first == null) 0 else dao.countOlderThan(convoId, first.date, first.id),
            if (last == null) 0 else dao.countNewerThan(convoId, last.date, last.id),
            projectedConvo.filtered to projectedConvo.walled
        )
    }

    private suspend fun applyWindow(window: PreparedWindow, useSubmit: Boolean): Boolean {
        val old = rows
        val revision = windowRevision
        val reactions = ReactionSettings.enabled(this)
        val (display, diff) = withContext(Dispatchers.Default) {
            val next = displayFrom(window.rows, reactions)
            next to if (useSubmit) MessageAdapter.prepareDiff(old, next.rows) else null
        }
        if (isFinishing || isDestroyed || !observingChanges || pendingRoute != null || revision != windowRevision || rows !== old) {
            tailDirty = true
            return false
        }
        // Re-check policy after the worker, before materializing any message body.
        val (live, stillVisible) = repo.db.withTransaction {
            val fresh = repo.db.conversations().byId(convoId)
            val ids = window.messages.map { it.id }
            val current = if (ids.isEmpty()) emptyList() else repo.db.messages().visibleByIds(convoId, ids)
            val byId = current.associateBy { it.id }
            val unchangedBodies = current.size == ids.size && window.messages.all { oldMessage ->
                byId[oldMessage.id]?.let { now ->
                    now.body == oldMessage.body && now.filterCode == oldMessage.filterCode &&
                        now.isMms == oldMessage.isMms && now.mmsIncomplete == oldMessage.mmsIncomplete
                } == true
            }
            val rowIds = window.rows.map { it.msg.id }
            val currentParts = if (rowIds.isEmpty()) emptyList() else repo.db.parts().visibleByMessages(rowIds)
            fresh to (unchangedBodies && currentParts.toSet() == window.rows.flatMap { it.parts }.toSet())
        }
        if (live == null) { finish(); return false }
        if (!observingChanges || isFinishing || isDestroyed) return false
        if (!canViewFilteredThread(live)) return false
        if (pendingRoute != null || revision != windowRevision || rows !== old) {
            tailDirty = true
            return false
        }
        // A filter transition changes the membership projection, not just the title.
        if (!stillVisible || window.policy != (live.filtered to live.walled)) {
            convo = live
            tailDirty = true
            return false
        }
        convo = live
        publishedWindowPolicy = window.policy
        windowMessages = window.messages
        hasMoreOlder = window.before > 0
        hasMoreNewer = window.after > 0
        windowRevision++
        loadedRows = ArrayList(window.rows)
        rows = display.rows
        hiddenTargets = display.targets
        hiddenIds = display.hidden
        // Compare only when a real style/background/resume event requested it.
        // The first bind captures the signature; normal Room refreshes use diff.
        val checkedStyle = if (styleRefreshRequested || lastBoundRowStyle == null) rowStyleSignature() else null
        val styleChanged = checkedStyle != null && checkedStyle != lastBoundRowStyle
        if (useSubmit && diff != null && !styleChanged) adapter.applyDiff(rows, diff)
        else {
            adapter.rows = rows
            adapter.notifyDataSetChanged()
        }
        if (checkedStyle != null) lastBoundRowStyle = checkedStyle
        styleRefreshRequested = false
        (binding.msgList.layoutManager as? BoundedLinearLayoutManager)?.let {
            it.totalBefore = window.before
            it.totalAfter = window.after
        }
        binding.msgList.invalidate()
        binding.emptyLabel.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        binding.msgList.visibility = View.VISIBLE
        recoverVisibleParts(window.rows)
        return true
    }

    private fun loadLatest(
        focusBottom: Boolean,
        navigationRequest: ThreadViewport? = null,
        then: (() -> Unit)? = null
    ) {
        if (loading) return
        loading = true
        lifecycleScope.launch {
            try {
                val t0 = System.currentTimeMillis()
                val prepared = repo.db.withTransaction {
                    prepareWindow(repo.db.messages().latest(convoId, PAGE).reversed())
                }
                if (navigationRequest != null &&
                    (!hasWindowFocus() || !navigationRequest.mayMoveViewport(currentViewport()))) return@launch
                if (!applyWindow(prepared, useSubmit = false)) return@launch
                Perf.logLoad(this@ThreadActivity, rows, System.currentTimeMillis() - t0, 0, 0, t0)
                if (focusBottom) {
                    binding.msgList.scrollToPosition(rows.lastIndex.coerceAtLeast(0))
                    enterComposeMode()
                }
                scheduleMarkRead()
                then?.invoke()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (observingChanges && !isFinishing) DsmsToast.makeText(this@ThreadActivity,
                    R.string.thread_page_load_failed, Toast.LENGTH_SHORT).show()
            } finally {
                finishWindowLoad()
            }
        }
    }

    private fun currentViewport(): ThreadViewport {
        val list = binding.msgList
        val layout = list.layoutManager as? LinearLayoutManager
        val focusedRow = list.focusedChild
        fun rowId(view: View?): Long? = view?.let {
            list.getChildViewHolder(it).itemId.takeUnless { id -> id == androidx.recyclerview.widget.RecyclerView.NO_ID }
        }
        val focusId = rowId(focusedRow)
        val focus = when {
            focusId != null -> ThreadViewport.Focus.Message(focusId)
            binding.composeInput.hasFocus() -> ThreadViewport.Focus.Reply
            else -> ThreadViewport.Focus.Other
        }
        val first = layout?.let { it.findViewByPosition(it.findFirstVisibleItemPosition()) }
        val anchor = focusedRow ?: first
        return ThreadViewport(
            viewportNavigation, focus, rowId(anchor), (anchor?.let { layout?.getDecoratedTop(it) } ?: list.paddingTop) - list.paddingTop,
            (layout?.findLastVisibleItemPosition() ?: -1) >= rows.lastIndex
        )
    }

    /** Restore only the exact row, never the new row occupying its former position. */
    private fun recoverMessageFocus(request: ThreadViewport) {
        val target = (request.focus as? ThreadViewport.Focus.Message)?.id ?: return
        val list = binding.msgList
        val revision = windowRevision
        list.postOnAnimation {
            if (revision != windowRevision || !list.isAttachedToWindow || !hasWindowFocus()) return@postOnAnimation
            val focused = currentFocus
            if (!request.mayRecoverRow(currentViewport(),
                    listOwnsFocus = focused === list || focused == null,
                    hasOtherFocus = focused != null && focused !== list && list.focusedChild == null)) {
                return@postOnAnimation
            }
            val row = list.findViewHolderForItemId(target)?.itemView
            if (row != null && row.isFocusable && row !== list.focusedChild) row.requestFocus()
        }
    }

    private data class PendingRoute(val target: Long, val atBox: Boolean, val navigation: Long)
    private var pendingRoute: PendingRoute? = null

    private fun requestRoute(targetMessageId: Long, atBox: Boolean) {
        cancelResumeComposerFocus()
        viewportNavigation++
        scroller?.cancelPendingFocus()
        pendingRoute = PendingRoute(targetMessageId, atBox, viewportNavigation)
        drainRoute()
    }

    private fun acceptedLocalSend(conversationId: Long, messageId: Long, viewportNavigationAtSubmit: Long) {
        if (conversationId != convoId || messageId <= 0) return
        tailDirty = true
        if (viewportNavigationAtSubmit == viewportNavigation && observingChanges) {
            pendingRoute = PendingRoute(messageId, true, viewportNavigation)
            drainRoute()
        } else if (!loading && !refreshingTail) onDataChanged()
    }

    private fun drainRoute(): Boolean {
        if (loading || refreshingTail || !observingChanges || !initialViewportQueued) return false
        val route = pendingRoute ?: return false
        pendingRoute = null
        if (route.navigation != viewportNavigation || isFinishing || isDestroyed) return false
        if (route.target > 0 && !route.atBox) loadAround(route.target, explicit = true)
        else if (route.target > 0) loadAround(route.target, explicit = true, atBox = true)
        else loadLatest(focusBottom = true)
        return true
    }

    private fun finishWindowLoad() {
        loading = false
        if (observingChanges && !drainRoute() && tailDirty && !refreshingTail) onDataChanged()
    }

    private fun loadOlder() = loadAdjacent(older = true)
    private fun loadNewer() = loadAdjacent(older = false)

    private fun loadAdjacent(older: Boolean) {
        if (loading || refreshingTail || windowMessages.isEmpty() ||
            (if (older) !hasMoreOlder else !hasMoreNewer)) return
        val base = windowMessages
        val edge = if (older) base.first() else base.last()
        val anchorId = currentViewport().viewportId
        loading = true
        if (older) binding.loadingBanner.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val (prepared, included) = try {
                    val dao = repo.db.messages()
                    repo.db.withTransaction {
                        val adjacent = if (older)
                            dao.olderThan(convoId, edge.date, edge.id, PAGE_MORE).reversed()
                        else dao.newerThan(convoId, edge.date, edge.id, PAGE_MORE)
                        // Re-read the current slice as well: appending to cached rows could
                        // keep a just-deleted message visible until the next refresh.
                        val current = dao.visibleBetween(
                            convoId, base.first().date, base.first().id, base.last().date, base.last().id,
                            MAX_WINDOW + 1
                        )
                        val candidates = if (older) adjacent + current else current + adjacent
                        val range = ThreadWindowPolicy.boundedRange(candidates.size, MAX_WINDOW,
                            candidates.indexOfFirst { it.id == anchorId }, towardOlder = older)
                        prepareWindow(candidates.slice(range)) to candidates.mapTo(HashSet()) { it.id }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Keep the existing window and both paging edges retryable.
                    if (windowMessages === base && hasWindowFocus() && !isFinishing) {
                        DsmsToast.makeText(this@ThreadActivity, R.string.thread_page_load_failed,
                            android.widget.Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }
                if (windowMessages !== base) return@launch
                val now = currentViewport()
                // The reader can move while the DB works. If trimming would evict
                // a still-valid new anchor, leave the window alone and let the next
                // direction key request a page from their new position.
                if (now.viewportId != null && now.viewportId in included &&
                    prepared.messages.none { it.id == now.viewportId }) {
                    return@launch
                }
                updateKeepingViewport(prepared)
            } finally {
                if (older) binding.loadingBanner.visibility = View.GONE
                finishWindowLoad()
            }
        }
    }

    private suspend fun updateKeepingViewport(window: PreparedWindow, followTail: Boolean = false) {
        val now = currentViewport()
        if (!applyWindow(window, useSubmit = true)) return
        if (hasWindowFocus() && now.navigation == viewportNavigation) {
            if (followTail && now.focus == ThreadViewport.Focus.Reply && now.atTail && rows.isNotEmpty()) {
                binding.msgList.scrollToPosition(rows.lastIndex)
            } else {
                val position = rows.indexOfFirst { it.msg.id == now.viewportId }
                if (position >= 0) {
                    (binding.msgList.layoutManager as? LinearLayoutManager)
                        ?.scrollToPositionWithOffset(position, now.offset)
                }
                recoverMessageFocus(now)
            }
        }
        scheduleMarkRead()
    }

    private fun restoreViewport(saved: SavedThreadViewport) {
        if (loading) return
        loading = true
        val startNavigation = viewportNavigation
        lifecycleScope.launch {
            try {
                val (prepared, restoredId) = repo.db.withTransaction {
                    val dao = repo.db.messages()
                    val exact = dao.visibleById(convoId, saved.id)
                    val date = exact?.date ?: saved.date
                    val id = exact?.id ?: saved.id
                    val older = dao.olderThan(convoId, date, id, PAGE / 2).reversed()
                    val newer = dao.newerThan(convoId, date, id, PAGE / 2)
                    val window = prepareWindow(older + listOfNotNull(exact) + newer)
                    val focusId = exact?.id?.let { window.rows.exactVisibleRow(it) }
                        ?: newer.firstNotNullOfOrNull { item -> window.rows.exactVisibleRow(item.id) }
                        ?: older.asReversed().firstNotNullOfOrNull { item -> window.rows.exactVisibleRow(item.id) }
                    window to focusId
                }
                if (viewportNavigation != startNavigation) return@launch
                if (!applyWindow(prepared, useSubmit = false)) return@launch
                val position = rows.indexOfFirst { it.msg.id == restoredId }
                if (position >= 0 && saved.scrollMode) {
                    scroller?.cancelPendingFocus()
                    setScrollModeUi()
                    val list = binding.msgList
                    val layout = list.layoutManager as? LinearLayoutManager
                    val offset = if (restoredId == saved.id) saved.offset else 0
                    val revision = windowRevision
                    val origin = currentFocus
                    // Do not skip positioning when a recreation is laid out before
                    // it receives window focus. Only focus attempts are focus-gated.
                    layout?.scrollToPositionWithOffset(position, offset)
                    fun focus(tries: Int) {
                        if (viewportNavigation != startNavigation || windowRevision != revision ||
                            composeMode || isFinishing || isDestroyed || !list.isAttachedToWindow) return
                        if (currentFocus != null && currentFocus !== origin && !list.hasFocus()) return
                        val row = list.findViewHolderForItemId(restoredId ?: return)?.itemView
                        if (!hasWindowFocus() || row == null || (!row.hasFocus() && !row.requestFocus())) {
                            if (tries > 0) list.postOnAnimation { focus(tries - 1) }
                        }
                    }
                    list.postOnAnimation { focus(8) }
                } else {
                    enterComposeMode()
                    if (position >= 0) (binding.msgList.layoutManager as? LinearLayoutManager)
                        ?.scrollToPositionWithOffset(position, if (restoredId == saved.id) saved.offset else 0)
                }
                scheduleMarkRead()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (observingChanges && !isFinishing) DsmsToast.makeText(this@ThreadActivity,
                    R.string.thread_page_load_failed, Toast.LENGTH_SHORT).show()
            } finally {
                pendingRestoredViewport = null
                finishWindowLoad()
            }
        }
    }

    private fun List<MessageRow>.exactVisibleRow(id: Long): Long? {
        return id.takeIf { any { row -> row.msg.id == id } }
    }

    private fun loadAround(targetId: Long, explicit: Boolean = false, atBox: Boolean = false) {
        if (loading) return
        loading = true
        val requestedNavigation = viewportNavigation
        lifecycleScope.launch {
            var useLatest = false
            try {
                val prepared = repo.db.withTransaction {
                    val dao = repo.db.messages()
                    val target = dao.visibleById(convoId, targetId) ?: return@withTransaction null
                    val older = dao.olderThan(convoId, target.date, target.id, PAGE / 2).reversed()
                    val newer = dao.newerThan(convoId, target.date, target.id, PAGE / 2)
                    prepareWindow(older + target + newer)
                }
                if (requestedNavigation != viewportNavigation) return@launch
                if (prepared == null) {
                    if (explicit) DsmsToast.makeText(this@ThreadActivity,
                        R.string.thread_message_unavailable, Toast.LENGTH_SHORT).show()
                    useLatest = true
                } else {
                    if (!applyWindow(prepared, useSubmit = false)) return@launch
                    val focusId = hiddenTargets[targetId] ?: targetId
                    val pos = rows.indexOfFirst { it.msg.id == focusId }
                    if (atBox) {
                        if (pos >= 0) binding.msgList.scrollToPosition(pos)
                        enterComposeMode()
                    } else if (pos >= 0) enterScrollMode(focusPos = pos)
                    else enterComposeMode()
                    scheduleMarkRead()
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (observingChanges && !isFinishing) DsmsToast.makeText(this@ThreadActivity,
                    R.string.thread_page_load_failed, Toast.LENGTH_SHORT).show()
            } finally {
                if (useLatest) {
                    loading = false
                    loadLatest(focusBottom = true)
                } else finishWindowLoad()
            }
        }
    }

    private fun onDataChanged() {
        if (!observingChanges || !initialViewportQueued || !::adapter.isInitialized) return
        if (drainRoute()) return
        if (loading || refreshingTail) {
            tailDirty = true
            return
        }
        tailDirty = false
        refreshingTail = true
        val request = currentViewport()
        val base = windowMessages
        val wasTailWindow = !hasMoreNewer
        val followTail = wasTailWindow && request.mayFollowTail(request)
        lifecycleScope.launch {
            try {
                repo.db.conversations().byId(convoId)?.let {
                    convo = it
                    if (!canViewFilteredThread(it)) return@launch
                    applyComposerPolicy(it)
                }
                val window = repo.db.withTransaction {
                    val dao = repo.db.messages()
                    val requested = maxOf(PAGE, base.size)
                    val messages = if (base.isEmpty() || followTail) {
                        dao.latest(convoId, requested).reversed()
                    } else {
                        val first = base.first()
                        val last = base.last()
                        val original = dao.visibleBetween(
                            convoId, first.date, first.id, last.date, last.id, MAX_WINDOW + 1
                        )
                        // Membership follows a formerly current tail even if a message
                        // bubble owns focus. Only viewport movement requires reply focus.
                        val slice = if (wasTailWindow) original + dao.newerThan(
                            convoId, last.date, last.id, PAGE_MORE
                        ) else original
                        if (slice.isNotEmpty()) {
                            val anchorIndex = slice.indexOfFirst { it.id == request.viewportId }
                            slice.slice(ThreadWindowPolicy.boundedRange(
                                slice.size, MAX_WINDOW, anchorIndex, towardOlder = !wasTailWindow
                            ))
                        } else {
                            // If every row in this historical window disappeared, reload
                            // around the same key, not from an unrelated latest slice.
                            val older = dao.olderThan(convoId, first.date, first.id, PAGE / 2).reversed()
                            val newer = dao.newerThan(convoId, first.date, first.id, PAGE / 2)
                            older + newer
                        }
                    }
                    prepareWindow(messages)
                }
                if (loading || windowMessages !== base) {
                    tailDirty = true
                    return@launch
                }
                val now = currentViewport()
                if (followTail && !request.mayFollowTail(now)) {
                    tailDirty = true
                    return@launch
                }
                // Refresh even when reading an old page. Stable RecyclerView IDs keep
                // an existing focused row; any explicit correction targets that same ID.
                updateKeepingViewport(window, followTail)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Keep the last authorized window; next invalidation retries. */ }
            finally {
                refreshingTail = false
                if (!drainRoute() && tailDirty && !loading) onDataChanged()
            }
        }
    }

    // ============================== compose <-> scroll boundary ==============================

    /** no symbols for soft-key actions in the top bar. With
     *  the soft-key bar showing, the options are on a soft key, so the
     *  three-dots button is hidden; only the small back arrow stays on the
     *  left. Touch phones (no soft-key bar) keep the dots to reach options. */
    private fun applyTopBarSymbols() {
        binding.btnOverflow.visibility =
            if (softkeys?.shouldShow() == true) View.GONE else View.VISIBLE
    }

    /** Header buttons are focusable ONLY while deliberately visited — the framework
     *  can never auto-park focus on them during a list re-layout or page load. */
    private fun setHeaderFocusable(on: Boolean) {
        binding.btnBack.isFocusable = on
        binding.btnOverflow.isFocusable = on
    }

    private fun enterHeader() {
        viewportNavigation++
        setHeaderFocusable(true)
        if (!binding.btnOverflow.requestFocus() && !binding.btnBack.requestFocus()) {
            setHeaderFocusable(false)
        }
    }

    private fun leaveHeader() {
        binding.msgList.requestFocus()
        setHeaderFocusable(false)
        val lm = binding.msgList.layoutManager as? LinearLayoutManager
        val first = lm?.findFirstCompletelyVisibleItemPosition()?.takeIf { it >= 0 }
            ?: lm?.findFirstVisibleItemPosition()?.takeIf { it >= 0 } ?: 0
        if (binding.msgList.hasFocus()) scroller?.postFocusPosition(first)
    }

    /** Compose-bar buttons for the current mode:
     *  - bar ON, normal: both on-screen buttons hidden (softkeys carry them)
     *  - bar ON, send-on-left: the + stays on screen at the left (attach /
     *    record / paste); Send lives on the LEFT softkey
     *  - bar OFF, normal: [ + ] [ box ] [ send ]
     *  - bar OFF, send-on-left: [ + ] [ send ] [ box ] with an explicit
     *    left-arrow focus chain box -> Send -> +, for keyboards that consume
     *    the right D-pad as Space (no escape to the right of the box). */
    private fun applyComposeButtonLayout() {
        val barShown = softkeys?.shouldShow() == true
        val sol = prefs.sendOnLeft
        binding.btnAttach.visibility = if (barShown && !sol) View.GONE else View.VISIBLE
        binding.btnSend.visibility = if (barShown) View.GONE else View.VISIBLE
        val bar = binding.composeBar
        val frame = binding.composeInput.parent as View
        val wantSendFirst = sol && !barShown
        val isSendFirst = bar.indexOfChild(binding.btnSend) in 0 until bar.indexOfChild(frame)
        if (wantSendFirst != isSendFirst) {
            bar.removeView(binding.btnAttach)
            bar.removeView(binding.btnSend)
            if (wantSendFirst) {
                bar.addView(binding.btnSend, 0)
                bar.addView(binding.btnAttach, 0)
            } else {
                bar.addView(binding.btnAttach, 0)
                bar.addView(binding.btnSend)
            }
        }
        if (wantSendFirst) {
            binding.composeInput.nextFocusLeftId = binding.btnSend.id
            binding.btnSend.nextFocusLeftId = binding.btnAttach.id
            binding.btnSend.nextFocusRightId = binding.composeInput.id
            binding.btnAttach.nextFocusRightId = binding.btnSend.id
        } else {
            binding.composeInput.nextFocusLeftId = View.NO_ID
            binding.btnSend.nextFocusLeftId = View.NO_ID
            binding.btnSend.nextFocusRightId = View.NO_ID
            binding.btnAttach.nextFocusRightId = View.NO_ID
        }
    }

    /** Compose mode: Menu | Send on the softkeys. Scroll mode: Menu | Open | Compose. */
    private fun updateSoftkeys() {
        if (selecting) { updateSelectionUi(); return }
        if (composeMode) {
            if (prefs.sendOnLeft) {
                // send-on-left: Send is the LEFT softkey, the right stays
                // blank (its action is null so the physical key is inert), and
                // attach/record/paste live on the on-screen + button
                softkeys?.set(
                    getString(R.string.softkey_send), null, null,
                    onLeft = { send() },
                    onCenter = null,
                    onRight = null,
                    onMenu = { threadOptions() }
                )
            } else {
                softkeys?.set(
                    getString(R.string.softkey_menu), null, getString(R.string.softkey_send),
                    onLeft = { threadOptions() },
                    onCenter = null,
                    onRight = { send() },
                    onMenu = { threadOptions() }
                )
            }
        } else {
            // scroll mode: the center opens the focused message (its actions); it
            // is NOT the selection action (that's entered by long-press / hold), so
            // it reads "Open", not "Select" — only real selection mode shows that
            softkeys?.set(
                getString(R.string.softkey_menu), getString(R.string.softkey_open),
                getString(R.string.softkey_compose),
                onLeft = { threadOptions() },
                onCenter = { binding.msgList.focusedChild?.performClick() },
                onRight = { enterComposeMode() },
                onMenu = { threadOptions() }
            )
        }
    }

    private fun updateCharCounter() {
        binding.charCounter.visibility = View.GONE
    }

    private fun updateSendHint() {
        // when the softkeys are D-pad selectable and in compose mode, the right
        // slot is Send — make D-pad-down from the text box land there first,
        // instead of Android's default nearest pick (the attach slot on the left)
        if (prefs.softkeysFocusable && composeMode && softkeys?.shouldShow() == true) {
            binding.composeInput.nextFocusDownId = if (prefs.sendOnLeft) binding.softkeyBar.softLeft.id else binding.softkeyBar.softRight.id
        } else {
            binding.composeInput.nextFocusDownId = View.NO_ID
        }
    }

    private fun enterComposeMode() {
        if (!draftEditable) return
        if (convo?.filtered != false) {
            if (convo?.filtered == true) DsmsToast.makeText(this, R.string.send_chat_filtered, Toast.LENGTH_SHORT).show()
            return
        }
        viewportNavigation++
        scroller?.cancelPendingFocus()
        val input = binding.composeInput
        val length = input.text?.length ?: 0
        val selection = replySelection ?: (input.selectionStart to input.selectionEnd)
        replySelection = null
        composeMode = true
        setCompact(false)
        input.maxLines = prefs.composeMaxLines
        binding.moreIndicator.visibility = View.GONE
        input.requestFocus()
        if (selection.first >= 0 && selection.second >= 0) {
            input.setSelection(selection.first.coerceAtMost(length), selection.second.coerceAtMost(length))
        } else {
            input.setSelection(length)
        }
        updateSoftkeys()
        updateSendHint()
    }

    private fun enterScrollMode(focusPos: Int = rows.size - 1) {
        if (rows.isEmpty()) return
        viewportNavigation++
        setScrollModeUi()
        // Do not focus the list itself first: it hands focus to its topmost child.
        val target = focusPos.coerceIn(0, rows.size - 1)
        if (target == rows.size - 1) focusBottomPinned() else scroller?.focusPosition(target)
    }

    private fun setScrollModeUi() {
        if (composeMode) {
            val input = binding.composeInput
            replySelection = input.selectionStart to input.selectionEnd
        }
        composeMode = false
        setCompact(true)
        binding.composeInput.maxLines = 1
        val multiline = (binding.composeInput.layout?.lineCount ?: 1) > 1 ||
            binding.composeInput.text?.contains('\n') == true
        binding.moreIndicator.visibility = if (multiline) View.VISIBLE else View.GONE
        updateSoftkeys()
        updateSendHint()
    }

    /** Focus the newest message but keep the list scrolled to the very bottom —
     *  a tall last message stays bottom-aligned until the next D-pad up sub-scrolls it. */
    private fun focusBottomPinned() {
        val pos = rows.indexOfLast { !it.isSystemLine }
        val id = rows.getOrNull(pos)?.msg?.id ?: return
        val list = binding.msgList
        val epoch = viewportNavigation
        val revision = windowRevision
        val origin = currentFocus
        fun current() = !composeMode && viewportNavigation == epoch && windowRevision == revision &&
            list.isAttachedToWindow && hasWindowFocus()
        fun attempt(remaining: Int) {
            if (!current() || (currentFocus != null && currentFocus !== origin && !list.hasFocus())) return
            val row = list.findViewHolderForItemId(id)?.itemView
            if (row == null || (!row.hasFocus() && !row.requestFocus())) {
                if (remaining > 0) list.postOnAnimation { attempt(remaining - 1) }
                return
            }
            list.postOnAnimation {
                if (!current() || list.focusedChild !== row || list.findViewHolderForItemId(id)?.itemView !== row) return@postOnAnimation
                val delta = row.bottom - (list.height - list.paddingBottom)
                if (delta != 0) list.scrollBy(0, delta)
            }
        }
        list.scrollToPosition(pos)
        list.postOnAnimation { attempt(4) }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!::binding.isInitialized) return
        if (!hasFocus) {
            boundaryJumpPress.cancel()
            viewportNavigation++
            scroller?.cancelPendingFocus()
            binding.msgList.removeCallbacks(markReadSoon)
            (binding.msgList.focusedChild?.let(binding.msgList::getChildViewHolder) as? MessageAdapter.VH)?.cancelPress?.invoke()
            holdToRecord.cancel()
        } else {
            restoreAuthorizedComposerFocus()
            scheduleMarkRead()
            // The text just written can be stored before this screen is in front; ask then.
        }
    }

    override fun onDestroy() {
        ChatNavigation.threadDestroyed(this)
        if (isFinishing) cameraCapture.abandon(this)
        draftRunnable?.let(draftHandler::removeCallbacks)
        holdToRecord.cancel()
        super.onDestroy()
    }

    /** Jump keys while a message is focused (UP/DOWN stay the
     *  small step with hold acceleration, in DpadScroller):
     *    LEFT / 2 / Page Up      one screen up      (held: keeps paging)
     *    RIGHT / 8 / Page Down   one screen down    (held: keeps paging)
     *    1                       top (oldest message of the whole chat)
     *    7                       bottom (newest message)
     *  1/7 act on key-up. */
    private fun handleJumpKey(event: KeyEvent): Boolean {
        val up = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_PAGE_UP -> true
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_PAGE_DOWN -> false
            KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_7 -> {
                val key = KeypadPressIdentity(event.keyCode, event.deviceId, event.downTime)
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                    !event.isCanceled && hasWindowFocus()) {
                    boundaryJumpPress.down(key, viewportNavigation)
                } else if (event.action == KeyEvent.ACTION_UP &&
                    boundaryJumpPress.up(key, viewportNavigation, event.isCanceled || !hasWindowFocus())) {
                    if (event.keyCode == KeyEvent.KEYCODE_1) jumpToTop() else jumpToBottom()
                }
                return true
            }
            else -> return false
        }
        if (event.action != KeyEvent.ACTION_DOWN) return true
        if (rows.isEmpty()) return true
        val rv = binding.msgList
        val lm = rv.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager ?: return true
        val pageH = (rv.height * 0.85f).toInt().coerceAtLeast(1)
        // raw scroll (the bounded manager only clamps focus-driven scrolls)
        rv.scrollBy(0, if (up) -pageH else pageH)
        val pos = if (up) lm.findFirstCompletelyVisibleItemPosition().takeIf { it >= 0 }
            ?: lm.findFirstVisibleItemPosition()
        else lm.findLastCompletelyVisibleItemPosition().takeIf { it >= 0 }
            ?: lm.findLastVisibleItemPosition()
        if (pos >= 0) {
            val v = lm.findViewByPosition(pos)
            if (v != null && v.isFocusable) v.requestFocus() else scroller?.focusPosition(pos, !up)
        }
        if (up && pos in 0..3) loadOlder()
        if (!up && hasMoreNewer && pos > rows.size - 5) loadNewer()
        showDateBubble()
        return true
    }

    /** "1": the very first message of the chat (loads the oldest page). */
    private fun jumpToTop() {
        if (loading) return
        if (!hasMoreOlder) {
            binding.msgList.scrollToPosition(0)
            scroller?.focusPosition(0, false)
            return
        }
        val request = currentViewport()
        loading = true
        lifecycleScope.launch {
            try {
                val prepared = repo.db.withTransaction {
                    prepareWindow(repo.db.messages().newerThan(convoId, Long.MIN_VALUE, Long.MIN_VALUE, PAGE))
                }
                if (hasWindowFocus() && request.mayMoveViewport(currentViewport())) {
                    if (!applyWindow(prepared, useSubmit = false)) return@launch
                    binding.msgList.scrollToPosition(0)
                    scroller?.postFocusPosition(0, false)
                }
            } finally {
                finishWindowLoad()
            }
        }
    }

    /** "7": the newest message (reloads the latest page if paged away). */
    private fun jumpToBottom() {
        if (loading) return
        if (hasMoreNewer) {
            val request = currentViewport()
            loadLatest(focusBottom = false, navigationRequest = request) {
                if (viewportNavigation == request.navigation && hasWindowFocus() &&
                    binding.msgList.hasFocus()) enterScrollMode()
            }
        } else {
            enterScrollMode()   // focuses the last row, pinned to the bottom
        }
    }

    private fun changesViewportIntent(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> {
            val row = binding.msgList.focusedChild
            row == null || binding.msgList.getChildAdapterPosition(row) > 0 || !loading
        }
        KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_2,
        KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_BACK -> true
        else -> false
    }

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) cancelResumeComposerFocus()
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            cancelResumeComposerFocus()
            if (event.repeatCount == 0) boundaryJumpPress.cancel()
            val repeatedBoundaryKey = event.repeatCount > 0 &&
                (event.keyCode == KeyEvent.KEYCODE_1 || event.keyCode == KeyEvent.KEYCODE_7)
            if (!repeatedBoundaryKey && changesViewportIntent(event.keyCode)) viewportNavigation++
        }
        if (holdToRecord.dispatch(event)) return true
        if (selecting && event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_BACK
        ) {
            exitSelection()
            return true
        }
        if (selecting && event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_DPAD_UP &&
            (binding.btnSelCancelThread.hasFocus() || binding.btnSelDeleteThread.hasFocus())
        ) {
            binding.msgList.requestFocus()
            val lm = binding.msgList.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager
            lm?.findLastVisibleItemPosition()?.takeIf { it >= 0 }?.let { scroller?.focusPosition(it) }
            return true
        }
        if (softkeys?.handleKey(event) == true) return true

        // a tall first message (a picture): keep scrolling it into view on
        // D-pad-up; only once its top is fully visible may focus leave the
        // list for the top bar
        if (event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_DPAD_UP
        ) {
            val fv = currentFocus
            if (fv != null && fv.parent === binding.msgList &&
                binding.msgList.getChildAdapterPosition(fv) == 0
            ) {
                if (fv.top < 0) {
                    val step = (80 * resources.displayMetrics.density).toInt()
                    binding.msgList.scrollBy(0, maxOf(fv.top, -step))
                    return true
                }
                if (hasMoreOlder || loading) {
                    // older history exists: pull it in before focus may leave
                    loadOlder()
                    return true
                }
            }
        }

        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_UP &&
            binding.composeInput.hasFocus()
        ) {
            val layout = binding.composeInput.layout
            val sel = binding.composeInput.selectionStart.coerceAtLeast(0)
            val line = if (layout != null) layout.getLineForOffset(sel) else 0
            if (line == 0) {
                if (binding.attachmentRow.visibility == View.VISIBLE) {
                    binding.attachmentRow.requestFocus()
                } else {
                    enterScrollMode()
                }
                return true
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && binding.attachmentRow.hasFocus()) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> { enterScrollMode(); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { enterComposeMode(); return true }
            }
        }

        if (binding.btnBack.hasFocus() || binding.btnOverflow.hasFocus()) {
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                leaveHeader()
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                return true // nothing above the header
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK) {
                // physical Back from the header means "leave this conversation",
                // same as the on-screen back arrow
                goBack()
                return true
            }
        } else if (binding.btnBack.isFocusable && !binding.btnBack.hasFocus() && !binding.btnOverflow.hasFocus()) {
            // focus moved elsewhere by other means: relock the header
            setHeaderFocusable(false)
        }
        if (binding.msgList.hasFocus() && handleJumpKey(event)) return true
        if (binding.msgList.hasFocus()) {
            if (scroller?.onKey(event) == true) {
                // prefetch older pages as the focus climbs
                val v = binding.msgList.focusedChild
                if (v != null && binding.msgList.getChildAdapterPosition(v) < 4) loadOlder()
                if (v != null && hasMoreNewer &&
                    binding.msgList.getChildAdapterPosition(v) > rows.size - 5
                ) loadNewer()
                if (event.repeatCount >= 3) showDateBubble()
                return true
            }
        }

        return super.dispatchKeyEvent(event)
    }

    /** Green key: send from the text box; call the sender of a received bubble; else nothing. */
    override fun onGreenKey() {
        if (!::binding.isInitialized || !::adapter.isInitialized) return
        val inputFocused = composeMode && binding.composeInput.hasFocus()
        val focused = binding.msgList.focusedChild
            ?.let { binding.msgList.getChildAdapterPosition(it) }
            ?.let { adapter.rows.getOrNull(it) }
        when (val action = GreenKeyPolicy.inChat(inputFocused, focused)) {
            GreenKeyPolicy.Action.Send -> send()
            is GreenKeyPolicy.Action.Call -> GreenKey.call(this, action.number)
            GreenKeyPolicy.Action.None -> {}
        }
    }

    // ============================== sending ==============================

    /** A video too long for this carrier's MMS cap gets the CUTTER instead
     *  of a refusal: cut to the computed max (with a typed start time), or
     *  cancel. Returns the attachment list to send, or null when the user
     *  bailed (the dialog re-sends through the same path). The limit is
     *  computed per phone and per clip — carrier byte cap from the device's
     *  own MMS config, audio share from the clip's real bitrate. */
    private suspend fun offerVideoCutIfNeeded(
        text: String, attachments: List<Triple<String, String, String>>
    ): List<Triple<String, String, String>>? {
        val vc = com.shomer.messages.util.VideoCompressor
        val over = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            attachments.firstOrNull { (path, mime, _) ->
                mime.startsWith("video/") && try {
                    val r = android.media.MediaMetadataRetriever()
                    r.setDataSource(path)
                    val ms = r.extractMetadata(
                        android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                    )?.toLongOrNull() ?: 0L
                    r.release()
                    ms / 1000 > vc.maxDurationSecFor(this@ThreadActivity, java.io.File(path))
                } catch (_: Exception) { false }
            }
        } ?: return attachments
        val (path, _, name) = over
        val maxS = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            vc.maxDurationSecFor(this@ThreadActivity, java.io.File(path))
        }
        val durMs = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val r = android.media.MediaMetadataRetriever()
                r.setDataSource(path)
                val d = r.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull() ?: 0L
                r.release(); d
            } catch (_: Exception) { 0L }
        }
        val input = android.widget.EditText(this).apply {
            hint = getString(R.string.seconds_short_hint)
            setText("0")
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val wrap = Dialogs.inputPanel(this, input, getString(R.string.cut_start_hint))
        val start = kotlinx.coroutines.suspendCancellableCoroutine<Long?> { continuation ->
            val dialog = DsmsAlertBuilder(this)
                .setTitle(R.string.cut_video_title)
                .setMessage(getString(R.string.cut_video_msg, durMs / 1000, maxS))
                .setView(wrap)
                .setPositiveButton(R.string.cut_and_send) { _, _ ->
                    val value = (input.text?.toString()?.toLongOrNull() ?: 0L)
                        .coerceIn(0L, (durMs / 1000 - maxS).coerceAtLeast(0L))
                    if (continuation.isActive) continuation.resume(value)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            dialog.setOnDismissListener {
                if (continuation.isActive) continuation.resume(null)
            }
        } ?: return null
        val cut = withContext(NonCancellable + kotlinx.coroutines.Dispatchers.IO) {
            val cache = vc.trim(this@ThreadActivity, File(path), start * 1000, maxS * 1000)
                ?: return@withContext null
            val dir = File(filesDir, "parts").apply { mkdirs() }
            runCatching {
                val durable = File.createTempFile("trimmed_", ".mp4", dir)
                if (cache.renameTo(durable)) durable else {
                    durable.delete()
                    null
                }
            }.getOrNull().also { cache.delete() }
        }
        if (cut == null) {
            DsmsToast.makeText(this, R.string.cut_failed, Toast.LENGTH_LONG).show()
            return null
        }
        return attachments.map { a ->
            if (a.first == path) Triple(cut.absolutePath, "video/mp4", name.substringBeforeLast('.', name) + "_cut.mp4") else a
        }
    }

    private fun send() = submitDraft(null)

    private fun submitDraft(scheduleAt: Long?) {
        if (submitting || !draftEditable) return
        val submittedConversation = convo ?: return
        if (submittedConversation.filtered) {
            DsmsToast.makeText(this, R.string.send_chat_filtered, Toast.LENGTH_LONG).show()
            return
        }
        val text = binding.composeInput.text?.toString().orEmpty()
        if (text.isBlank() && pendingAttachments.isEmpty() && stagingJob?.isActive != true) return
        val expected = draftBaseline ?: return
        val submitNavigation = viewportNavigation
        cancelResumeComposerFocus()
        submitting = true
        binding.composeInput.isEnabled = false
        lifecycleScope.launch {
            var replacements = emptyList<Triple<String, String, String>>()
            var ownershipTransferred = false
            var acceptedMessageId: Long? = null
            try {
                stagingJob?.join()
                val attachments = pendingAttachments.toList()
                if (scheduleAt != null && (text.isBlank() || attachments.isNotEmpty())) {
                    DsmsToast.makeText(this@ThreadActivity, R.string.schedule_needs_text, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val ready = if (attachments.isNotEmpty() &&
                    !com.shomer.messages.data.NotesChat.isNotes(submittedConversation)) {
                    offerVideoCutIfNeeded(text, attachments) ?: return@launch
                } else attachments
                val original = attachments.mapTo(HashSet()) { it.first }
                replacements = ready.filterNot { it.first in original }
                val submitted = liveDraft(expected, ready).copy(text = text)
                val state = ForwardHandoff.State(text, ready, submittedConversation.addressList(), "",
                    submittedConversation.groupMode, submitted.start, submitted.end)
                val result = withContext(NonCancellable + kotlinx.coroutines.Dispatchers.IO) {
                    // First make the exact editor durable, even if checkpoint creation
                    // later fails or Android kills the process before local admission.
                    if (!prefs.saveThreadDraft(convoId, expected, submitted, durable = true)) null
                    else threadAdmission.submit(convoId, submitted, submitted, state, scheduleAt)
                }
                if (result == null) {
                    DsmsToast.makeText(this@ThreadActivity, R.string.compose_admission_draft_kept, Toast.LENGTH_LONG).show()
                    return@launch
                }
                val stored = prefs.storedDraft(convoId)
                // The draft or durable journal owns these replacements even if
                // local queue admission is rejected or cannot be confirmed.
                ownershipTransferred = true
                if (result.acceptedId != null) {
                    acceptedMessageId = result.acceptedId
                    com.shomer.messages.util.ClipboardGuard.clearIfStillPasted(applicationContext)
                }
                // Only install the exact owned outcome. A concurrent editor's
                // changed snapshot remains persisted and this live text stays held.
                admissionBlocked = !result.editable
                if (result.editable || stored.attachments == submitted.attachments) installThreadDraft(stored)
                val transmitted = ready.mapTo(HashSet()) { it.first }
                repo.releaseDraftParts(attachments.filterNot { it.first in transmitted }.map { it.first })
                if (result.acceptedId != null && result.editable) {
                    repo.releaseDraftParts(ready.map { it.first })
                    repo.scope.launch { repo.refreshDraftPreview(convoId) }
                    if (ready.isNotEmpty()) repo.requestCompressionCleanup()
                } else DsmsToast.makeText(this@ThreadActivity,
                    if (admissionBlocked) R.string.compose_admission_unknown else R.string.compose_admission_draft_kept,
                    Toast.LENGTH_LONG).show()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                DsmsToast.makeText(this@ThreadActivity, R.string.delivery_failed_plain, Toast.LENGTH_SHORT).show()
            } finally {
                if (!ownershipTransferred) repo.releaseDraftParts(replacements.map { it.first })
                submitting = false
                binding.composeInput.isEnabled = draftEditable
                binding.btnSend.isEnabled = draftEditable
                binding.btnAttach.isEnabled = draftEditable
                val ownsViewport = viewportNavigation == submitNavigation
                if (draftEditable && threadShown && hasWindowFocus() && ownsViewport && composeMode) enterComposeMode()
                // Focus restoration itself advances the viewport token.
                // Only a user navigation (not our own focus repair) may
                // supersede the exact accepted local receipt route.
                acceptedMessageId?.let { acceptedLocalSend(convoId, it,
                    if (ownsViewport) viewportNavigation else submitNavigation) }
            }
        }
    }

    /** Overflow never enters a draft piecemeal. It stays available under Thread options. */
    private fun applySharedContent(c: ConversationEntity, token: String? = null) {
        lifecycleScope.launch {
            val current = repo.db.conversations().byId(c.id) ?: return@launch
            val share = withContext(kotlinx.coroutines.Dispatchers.IO) {
                ThreadShareHandoff.pending(this@ThreadActivity, current, token)
            }
            if (share == null) {
                DsmsToast.makeText(this@ThreadActivity, R.string.thread_share_unavailable, Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (isFinishing || isDestroyed) return@launch
            val busy = submitting || !draftEditable || hasUnsent() || stagingJob?.isActive == true || prefs.storedDraft(c.id).hasContent
            val dialog = DsmsAlertBuilder(this@ThreadActivity)
                .setTitle(R.string.thread_share_pending)
                .setMessage(if (busy) R.string.thread_share_waiting_draft else R.string.thread_share_can_load)
                .setNegativeButton(R.string.thread_share_keep_pending, null)
                .setNeutralButton(R.string.draft_discard_item) { _, _ ->
                    DsmsAlertBuilder(this@ThreadActivity).destructive()
                        .setMessage(R.string.thread_share_discard_confirm)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.draft_discard_item) { _, _ ->
                            lifecycleScope.launch {
                                val discarded = withContext(NonCancellable + kotlinx.coroutines.Dispatchers.IO) {
                                    ThreadShareHandoff.discard(applicationContext, c.id, share)
                                }
                                if (!discarded) DsmsToast.makeText(this@ThreadActivity,
                                    R.string.thread_share_still_pending, Toast.LENGTH_LONG).show()
                            }
                        }.show()
                }
            if (!busy) dialog.setPositiveButton(R.string.thread_share_load) { _, _ -> loadThreadShare(c, share) }
            dialog.show()
        }
    }

    private fun loadThreadShare(c: ConversationEntity, share: ThreadShareHandoff.Pending) {
        if (submitting || !draftEditable || hasUnsent() || stagingJob?.isActive == true) {
            DsmsToast.makeText(this, R.string.thread_share_waiting_draft, Toast.LENGTH_LONG).show()
            return
        }
        cancelResumeComposerFocus()
        submitting = true
        binding.composeInput.isEnabled = false
        lifecycleScope.launch {
            try {
                val generation = draftGeneration ?: return@launch
                val next = withContext(NonCancellable + kotlinx.coroutines.Dispatchers.IO) {
                    if (!ThreadShareHandoff.fits(applicationContext, share.parts)) null
                    else repo.db.withTransaction {
                        val latest = repo.db.conversations().byId(c.id) ?: return@withTransaction null
                        val valid = ThreadShareHandoff.pending(applicationContext, latest, share.token)
                        if (valid?.raw != share.raw) null
                        else prefs.adoptThreadShare(c.id, share.raw, generation, share.text, DraftPrompt.encode(share.parts))
                    }
                }
                if (next == null) {
                    DsmsToast.makeText(this@ThreadActivity, R.string.thread_share_still_pending, Toast.LENGTH_LONG).show()
                    return@launch
                }
                draftGeneration = next
                draftBaseline = prefs.storedDraft(c.id)
                binding.composeInput.setText(share.text)
                binding.composeInput.setSelection(share.text.length)
                pendingAttachments.addAll(share.parts)
                updateAttachmentChip()
                repo.scope.launch { repo.refreshDraftPreview(c.id) }
                binding.composeInput.isEnabled = true
                submitting = false
                enterComposeMode()
            } finally {
                submitting = false
                binding.composeInput.isEnabled = true
            }
        }
    }

    private fun addRecordedAttachment(path: String, mime: String, name: String) {
        if (com.shomer.messages.util.AttachLimits.fits(this, pendingAttachments, mime, File(path).length())) {
            addAttachment(path, mime, name)
        } else {
            ComposeAttachments.ownedPart(this, path)?.delete()
            DsmsToast.makeText(this, R.string.attachment_too_large, Toast.LENGTH_SHORT).show()
        }
    }

    private fun addAttachment(path: String, mime: String, name: String) {
        if (!draftEditable) { repo.releaseDraftParts(listOf(path)); return }
        pendingAttachments.add(Triple(path, mime, name))
        updateAttachmentChip()
        saveDraft()
        if (!submitting) enterComposeMode()
    }

    private fun updateAttachmentChip() {
        if (pendingAttachments.isEmpty()) {
            binding.attachmentRow.visibility = View.GONE
            binding.attachThumb.setImageDrawable(null)
            return
        }
        binding.attachmentRow.visibility = View.VISIBLE
        binding.attachmentName.text =
            if (pendingAttachments.size == 1)
                getString(R.string.attached_label, pendingAttachments[0].third)
            else getString(R.string.attached_n, pendingAttachments.size)
        val visual = pendingAttachments.firstOrNull {
            it.second.startsWith("image/") || it.second.startsWith("video/")
        }
        if (visual != null) {
            binding.attachThumb.visibility = View.VISIBLE
            binding.attachThumb.load(File(visual.first)) { size(96, 96) }
        } else {
            binding.attachThumb.visibility = View.GONE
        }
    }

    /** OK on the chip: list every staged file — pick one to remove, or remove all. */
    private fun manageAttachments() {
        if (submitting || !draftEditable || pendingAttachments.isEmpty()) return
        val snapshot = pendingAttachments.toList()
        val labels = snapshot.map { it.third } + getString(R.string.remove_all)
        DsmsAlertBuilder(this)
            .setTitle(getString(R.string.attached_n, snapshot.size))
            .setItems(labels.toTypedArray()) { _, which ->
                val item = snapshot.getOrNull(which)
                fun remove(attachment: Triple<String, String, String>) {
                    if (pendingAttachments.remove(attachment)) {
                        if (saveDraft(durable = true)) repo.releaseDraftParts(listOf(attachment.first))
                        else pendingAttachments.add(attachment)
                    }
                    updateAttachmentChip()
                    enterComposeMode()
                }
                if (item == null) snapshot.forEach(::remove)
                else showDraftAttachmentActions(this, item) { remove(item) }
            }
            .show()
    }

    private fun clearAttachments(deleteFiles: Boolean) {
        if (deleteFiles) repo.releaseDraftParts(pendingAttachments.map { it.first })
        pendingAttachments.clear()
        binding.attachmentRow.visibility = View.GONE
        binding.attachThumb.setImageDrawable(null)
    }

    private fun pickAttachment() {
        if (!draftEditable || submitting) return
        // full Attach list. "Record audio" lives in the small first
        // popup (AttachOrPaste) only; Photo / Video / From gallery are one
        // "Photo/Video" item that opens the gallery picker (images+videos).
        // Rows stay centered (exception to the compact left rows) and the
        // pop-up is narrowed to its labels.
        val labels = arrayOf(
                getString(R.string.attach_menu_photo_video),
                getString(R.string.attach_menu_camera),
                getString(R.string.attach_menu_contact),
                getString(R.string.attach_menu_audio),
                getString(R.string.attach_menu_file),
                getString(R.string.attach_menu_emoji),
                getString(R.string.quick_reply)
            )
        val d = Dialogs.centeredItems(DsmsAlertBuilder(this), labels) { which ->
                when (which) {
                    // our own Photo/Video grid; "Other gallery…" = old route
                    0 -> MediaPickerDialog.show(
                        this,
                        maxItems = com.shomer.messages.util.AttachLimits.MAX_ITEMS -
                            pendingAttachments.size,
                        maxVideos = if (pendingAttachments.any { it.second.startsWith("video/") }) 0 else 1,
                        onOtherGallery = { pickFromGalleryApp() }
                    ) { deliverPicked(it) }
                    // the phone's own Contacts and Music apps
                    // (our in-app lists only as a fallback when there is none)
                    // Camera: in-app Photo / Video choice, then the camera app
                    1 -> cameraCapture.choose(this, { pendingAttachments }, ::cameraOwner)
                    2 -> pickContactAttachment()
                    3 -> pickAudioFromMusicApp()
                    4 -> pickFileAttachment()
                    5 -> EmojiPicker.show(this, binding.composeInput)
                    6 -> QuickReplies.showPicker(this) { r ->
                        QuickReplies.insert(binding.composeInput, r)
                    }
                }
            }
            .create()
        // final width BEFORE the first frame (no jump)
        Dialogs.narrowToLabels(d, labels)
        d.show()
    }

    /** The gallery app's OWN picker, straight up (user request; on phones
     *  whose GET_CONTENT chooser is broken — Schok — this is the reliable
     *  route). Falls back to the pictures flow when no gallery responds.
     *  Results come back through the same 201 handler as pickMedia. */
    private fun pickFromGalleryApp() {
        // no system ask when All files access already covers reading media
        // (it popped up on every Gallery press on the Flip 2)
        if (android.os.Build.VERSION.SDK_INT <= 32 &&
            !(android.os.Build.VERSION.SDK_INT >= 30 && android.os.Environment.isExternalStorageManager()) &&
            checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE), 71)
        }
        // pictures AND videos (user request). "image/* video/*" is not a
        // valid single MIME — galleries ignored the video half. Layered:
        // (1) GET_CONTENT */* with both types listed (galleries that honor
        //     EXTRA_MIME_TYPES show one combined grid),
        // (2) PICK on the media provider (many OEM galleries show all media),
        // (3) the old image-only PICK as the floor.
        // The chosen layer is logged so field logs tell us per phone.
        fun tryStart(i: Intent, tag: String): Boolean = try {
            startActivityForResult(i, 201)
            com.shomer.messages.util.DiagLog.log(
                this, "attach", "gallery picker via $tag")
            true
        } catch (_: Exception) { false }
        val both = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
            InAppPickers.askMultiple(this)
        }
        val pickAll = Intent(Intent.ACTION_PICK).apply {
            setDataAndType(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "*/*")
            // most galleries ignore this on PICK; harmless where they do
            InAppPickers.askMultiple(this)
        }
        val pickImages = Intent(Intent.ACTION_PICK).apply {
            setDataAndType(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*")
            InAppPickers.askMultiple(this)
        }
        // the phone's REAL gallery app first, opened
        // explicitly (never the file manager / DocumentsUI, no chooser)
        val gallery = InAppPickers.galleryIntent(this)
        if (gallery != null && tryStart(gallery, "gallery-app " + gallery.component?.packageName)) return
        // ORDER MATTERS (08-09 log: "via get-content-both" opened the Files
        // UI, not the gallery): ACTION_PICK is the gallery's verb — it goes
        // first; GET_CONTENT-with-both-types is the fallback for phones whose
        // gallery ignores PICK; image-only PICK is the floor.
        if (!tryStart(pickAll, "pick-all-media") &&
            !(both.resolveActivity(packageManager) != null && tryStart(both, "get-content-both")) &&
            !tryStart(pickImages, "pick-images")
        ) {
            pickMedia("image/*", null)
        }
    }

    /** Typed picker: gallery/file apps filtered to [mime], with a capture app
     *  (camera / recorder) offered alongside. No OPENABLE category — some
     *  music apps return tracks that category filters out. */
    private fun pickMedia(mime: String, capture: Intent?) {
        // media-store uris returned by gallery/music apps need this on older
        // Android; without it the copy dies with a SecurityException
        // no system ask when All files access already covers reading media
        // (it popped up on every Gallery press on the Flip 2)
        if (android.os.Build.VERSION.SDK_INT <= 32 &&
            !(android.os.Build.VERSION.SDK_INT >= 30 && android.os.Environment.isExternalStorageManager()) &&
            checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE), 71)
        }
        // some keypad phones (Schok Classic Flip in the field) have no app
        // registered for GET_CONTENT, so the chooser came up empty or threw —
        // fall back to the classic gallery picker, then the documents UI
        fun tryStart(i: Intent): Boolean = try {
            startActivityForResult(i, 201); true
        } catch (_: Exception) { false }
        val pick = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = mime
            InAppPickers.askMultiple(this)
        }
        val chooser = Intent.createChooser(pick, getString(R.string.softkey_attach))
        if (capture != null) {
            chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(capture))
        }
        val started = (pick.resolveActivity(packageManager) != null && tryStart(chooser)) ||
            tryStart(Intent(Intent.ACTION_PICK).apply {
                setDataAndType(
                    if (mime.startsWith("video"))
                        android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    else android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    mime
                )
            }) ||
            tryStart(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = mime
            })
        if (!started) {
            com.shomer.messages.ui.DsmsToast.makeText(this, R.string.no_gallery,
                android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /** In-app voice recording: the fleet's recorder apps don't implement the
     *  capture contract, so we record ourselves and attach deterministically. */
    private fun recordAudioAttachment() {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 72)
            com.shomer.messages.ui.DsmsToast.makeText(
                this, R.string.mic_permission_hint, android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        AudioRecorderDialog.show(this, maxBytes = { VoiceRecordingBudget.available(this, pendingAttachments, binding.composeInput.text.toString()) }) { path, mime, name ->
            addRecordedAttachment(path, mime, name)
        }
    }

    private val cameraCapture = CameraCapture()
    private fun cameraOwner(): String? = draftGeneration
        ?.takeIf { convoId > 0 && prefs.storedDraft(convoId).generation == it }
        ?.let { "thread:$convoId:$it" }

    /** Files: the system file picker directly (ACTION_OPEN_DOCUMENT goes
     *  straight to it; GET_CONTENT + chooser listed every app twice). If
     *  the phone has no file picker, our own D-pad file browser. */
    private fun pickFileAttachment() {
        // the phone's file manager, opened DIRECTLY (explicit
        // component, no chooser); none found -> our own D-pad file browser
        val direct = InAppPickers.fileManagerIntent(this)
        if (direct != null) {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(direct, 201)
                return
            } catch (_: Exception) {}
        }
        FileBrowserDialog.show(this,
            emptyList(),
            { uri, _ -> stagePickedUris(listOf(uri), localPicker = true) },
            boundary = android.os.Environment.getExternalStorageDirectory())
    }

    /** Hand in-app picks to the same code as a picker app's result. */
    private fun deliverPicked(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        val data = Intent()
        val clip = android.content.ClipData.newRawUri("pick", uris[0])
        for (k in 1 until uris.size) clip.addItem(android.content.ClipData.Item(uris[k]))
        data.clipData = clip
        @Suppress("DEPRECATION")
        onActivityResult(201, RESULT_OK, data)
    }

    /** Attach > Contact: the phone's Contacts app (result: 231). */
    private fun pickContactAttachment() {
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(
                Intent(Intent.ACTION_PICK, android.provider.ContactsContract.Contacts.CONTENT_URI), 231
            )
        } catch (_: Exception) {
            // no Contacts app answers: our own list as the fallback
            InAppPickers.pickContact(this) { stageContactVcf(it) }
        }
    }

    /** Attach > Audio: the phone's Music app, opened directly (result: the
     *  normal attach handler, 201). Fallback: our own list. */
    private fun pickAudioFromMusicApp() {
        val music = InAppPickers.musicIntent(this)
        if (music != null) {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(music, 201)
                return
            } catch (_: Exception) {}
        }
        InAppPickers.pickAudio(this, onRecord = { recordAudioAttachment() }) {
            deliverPicked(listOf(it))
        }
    }

    private fun stageContactVcf(contactUri: android.net.Uri) {
        ContactAttachment.pick(this, contactUri, current = { pendingAttachments.toList() },
            canAttach = { !submitting }) { path, mime, name ->
            addAttachment(path, mime, name)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CHAT_BG || requestCode == ChatBackground.REQ_BG_GALLERY ||
            requestCode == ChatBackground.REQ_BG_DARK) {
            if (resultCode == RESULT_OK) {
                val uri = data?.data
                val target = backgroundPictureTarget(convoId, common = false,
                    dark = requestCode == ChatBackground.REQ_BG_DARK)
                if (uri != null && target != null) {
                    lifecycleScope.launch {
                        if (importBackgroundPicture(uri, target)) applyChatBackground()
                    }
                } else {
                    DsmsToast.makeText(this, R.string.background_picture_not_saved,
                        android.widget.Toast.LENGTH_LONG).show()
                }
            }
            return
        }
        if (requestCode == 231 && resultCode == RESULT_OK) {
            data?.data?.let { stageContactVcf(it) }
            return
        }
        if (requestCode == CameraCapture.REQ) {
            cameraCapture.onResult(this, resultCode, data, { pendingAttachments }, ::cameraOwner, stagingJob) { p, m, n -> addAttachment(p, m, n) }?.let { stagingJob = it }
            return
        }
        if (requestCode == 201 && resultCode == RESULT_OK) {
            val uris = ArrayList<android.net.Uri>()
            uris.addAll(InAppPickers.resultUris(this, data))
            if (uris.isEmpty()) return
            stagePickedUris(uris)
        }
    }

    private fun stagePickedUris(uris: List<android.net.Uri>, localPicker: Boolean = false) {
        if (!draftEditable || submitting) return
        val previous = stagingJob
        stagingJob = lifecycleScope.launch {
            previous?.join()
            val failures = AttachmentFailures((uris.size - 64).coerceAtLeast(0))
            for (uri in uris.take(64).distinct()) {
                val result = ComposeAttachments.stage(this@ThreadActivity, uri, pendingAttachments.toList(),
                    localPicker = localPicker)
                val item = result.item
                if (item == null) failures.add(result.failure) else addAttachment(item.first, item.second, item.third)
            }
            failures.show(this@ThreadActivity)
        }
    }

    // ============================== message press / hold ==============================

    /** Long text, or a row taller than the visible list (cut off). */
    private fun isLongRow(row: MessageRow): Boolean {
        val pos = rows.indexOfFirst { it.msg.id == row.msg.id }
        val h = binding.msgList.findViewHolderForAdapterPosition(pos)?.itemView?.height ?: 0
        val listH = binding.msgList.height - binding.msgList.paddingTop - binding.msgList.paddingBottom
        return LongTextReader.isLong(row.msg.body, h, listH)
    }

    private fun pressMessage(row: MessageRow) {
        if (row.isSystemLine || publishedWindowPolicy == null || !binding.msgList.isShown ||
            rows.none { it.msg.id == row.msg.id }) return
        if (selecting) { toggleSelected(row); return }
        val navigation = viewportNavigation
        lifecycleScope.launch {
            // One fresh projection, not two full-row comparisons: delivery
            // ticks/read flags between queries must not swallow a media tap.
            val current = currentVisibleRow(row)
            if (navigation != viewportNavigation || !hasWindowFocus()) return@launch
            if (current == null) DsmsToast.makeText(this@ThreadActivity,
                R.string.thread_message_unavailable, Toast.LENGTH_SHORT).show()
            else pressVisibleMessage(current)
        }
    }

    private suspend fun currentVisibleRow(row: MessageRow): MessageRow? {
        val authorizedPolicy = publishedWindowPolicy ?: return null
        val unlockedFilter = filteredAccess
        return repo.db.withTransaction {
            // Do not let an action on a formerly visible row cross a fresh
            // visibility-policy transition while notification delivery is pending.
            val liveConversation = repo.db.conversations().byId(convoId) ?: return@withTransaction null
            if ((liveConversation.filtered to liveConversation.walled) != authorizedPolicy ||
                (liveConversation.filtered && !liveConversation.walled && !unlockedFilter)) return@withTransaction null
            val live = repo.db.messages().visibleById(convoId, row.msg.id) ?: return@withTransaction null
            val parts = repo.db.parts().visibleByMessages(listOf(live.id))
            val elements = repo.db.elements().visibleByMessages(listOf(live.id))
            row.copy(msg = live, parts = parts, elements = elements,
                reactions = if (live.filterCode.isNotEmpty() || live.body != row.msg.body) emptyList() else row.reactions)
        }
    }

    private fun pressVisibleMessage(row: MessageRow) {
        val m = row.msg
        // A complete local attachment is independent of its carrier's
        // delivery state. Retry, cancel and receipt details remain in Menu.
        if (row.parts.isNotEmpty()) {
            if (row.parts.size > 1 || hasLongText(row)) chooseAttachment(row)
            else openAttachment(row, 0)
            return
        }
        when (m.status) {
            MsgStatus.FAILED, MsgStatus.RETRYING -> {
                val waiting = m.status == MsgStatus.RETRYING
                val unavailable = com.shomer.messages.util.AutoRetry.unavailableReason(this, m.subId)
                val automaticLabel = if (waiting) R.string.auto_retry_cancel
                    else R.string.retry_on_service
                DsmsAlertBuilder(this)
                    .apply { if (waiting && unavailable != null) setTitle(unavailable) }
                    .setItems(arrayOf(
                        getString(R.string.retry), getString(automaticLabel), getString(R.string.delete)
                    )) { _, w ->
                        when (w) {
                            0 -> lifecycleScope.launch { repo.retry(m.id) }
                            1 -> if (waiting) cancelWaitingRetry(m.id)
                                else com.shomer.messages.util.AutoRetry.add(this, m.id)
                            2 -> deleteMessage(m)
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
                return
            }
            MsgStatus.CANCELED, MsgStatus.SEND_INTERRUPTED -> {
                stateDialog(row, R.string.resend) { lifecycleScope.launch { repo.retry(m.id) } }
                return
            }
            MsgStatus.SEND_UNCONFIRMED -> {
                DsmsAlertBuilder(this)
                    .setMessage(R.string.send_unconfirmed_explanation)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
                return
            }
            MsgStatus.SCHEDULED, MsgStatus.SCHEDULE_MISSED, MsgStatus.SCHEDULE_ALARM_FAILED -> {
                val items = mutableListOf<Pair<Int, () -> Unit>>()
                if (m.status == MsgStatus.SCHEDULE_ALARM_FAILED) {
                    items += R.string.schedule_retry_alarm to { retryScheduledAlarm(m.id) }
                }
                items += R.string.send_now to { lifecycleScope.launch { repo.sendScheduledNow(m.id) } }
                items += R.string.cancel_schedule to { lifecycleScope.launch { repo.cancelScheduled(m.id) } }
                items += R.string.message_options to { holdMessage(row) }
                DsmsAlertBuilder(this)
                    .apply {
                        if (m.status == MsgStatus.SCHEDULE_MISSED) setTitle(R.string.status_schedule_missed)
                        if (m.status == MsgStatus.SCHEDULE_ALARM_FAILED) setTitle(R.string.status_schedule_alarm_failed)
                    }
                    .setItems(items.map { getString(it.first) }.toTypedArray()) { _, which ->
                        items[which].second()
                    }.show()
                return
            }
        }
        when {
            com.shomer.messages.data.MmsStub.isStub(m.body) -> {
                lifecycleScope.launch {
                    val ok = withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.shomer.messages.sms.MmsPushReceiver.fetch(applicationContext, m.telephonyId, m.providerFingerprint)
                    }
                    DsmsToast.makeText(this@ThreadActivity,
                        if (ok) R.string.mms_downloading else R.string.mms_download_unavailable,
                        Toast.LENGTH_SHORT).show()
                }
            }
            // a long text opens the full-screen reader; OK inside
            // it still offers the links/numbers
            row.parts.isEmpty() && isLongRow(row) -> LongTextReader.show(
                this, row.senderName.ifBlank { convo?.displayTitle() ?: "" }, m.body,
                if (row.elements.isNotEmpty()) {
                    { ElementActions.showForMessage(this, row.elements) { num -> messageNumber(num) } }
                } else null
            )
            row.elements.isNotEmpty() -> ElementActions.showForMessage(this, row.elements) { num -> messageNumber(num) }
            m.mmsIncomplete -> retryLocalMms(m.id)
            else -> { /* plain text, no elements: press does nothing (by design) */ }
        }
    }

    private fun retryLocalMms(id: Long) {
        lifecycleScope.launch {
            val complete = repo.retryIncompleteMms(id)
            DsmsToast.makeText(this@ThreadActivity,
                if (complete) R.string.mms_recovered else R.string.mms_incomplete,
                Toast.LENGTH_SHORT).show()
        }
    }

    private fun stateDialog(row: MessageRow, primaryRes: Int, primary: () -> Unit) {
        val items = arrayOf(getString(primaryRes), getString(R.string.message_options))
        DsmsAlertBuilder(this)
            .setItems(items) { _, which ->
                if (which == 0) primary() else holdMessage(row)
            }.show()
    }

    private fun messageNumber(number: String) {
        lifecycleScope.launch {
            val c = repo.getOrCreateConversation(listOf(number))
            ChatNavigation.open(this@ThreadActivity, ChatRoute(c.id, atBox = true))
        }
    }

    private suspend fun visibleAttachment(candidate: com.shomer.messages.data.PartEntity):
        com.shomer.messages.data.PartEntity? {
        val live = repo.db.parts().visiblePart(convoId, candidate.id)
            ?.takeIf { it.messageId == candidate.messageId }
        if (live == null) {
            DsmsToast.makeText(this, R.string.thread_attachment_unavailable, Toast.LENGTH_SHORT).show()
        }
        return live
    }

    private fun openPartExternally(
        candidate: com.shomer.messages.data.PartEntity,
        mimeOverride: String? = null
    ) {
        lifecycleScope.launch {
            val navigation = viewportNavigation
            val part = VisibleAttachment.load(applicationContext, repo, convoId, candidate, allowFiltered = filteredAccess)
            if (navigation != viewportNavigation || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                isFinishing || isDestroyed) return@launch
            if (part == null) DsmsToast.makeText(this@ThreadActivity, R.string.thread_attachment_unavailable,
                Toast.LENGTH_SHORT).show()
            else openVisiblePartExternally(part, mimeOverride ?: part.mimeType)
        }
    }

    private fun openVisiblePartExternally(part: com.shomer.messages.data.PartEntity, mime: String) {
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "$packageName.fileprovider", File(part.filePath)
            )
            val view = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (part.isAudio()) {
                // the phone's stock/default audio player directly; chooser only as fallback
                val def = packageManager.resolveActivity(view, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
                    ?.activityInfo
                if (def != null && def.packageName != "android" && !def.name.contains("Resolver")) {
                    view.setClassName(def.packageName, def.name)
                    startActivity(view)
                } else {
                    startActivity(Intent.createChooser(view, getString(R.string.player_open_with))
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                }
                return
            }
            startActivity(view)
        } catch (_: Exception) {
            com.shomer.messages.ui.DsmsToast.makeText(this, R.string.no_app_for_file,
                android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /** Text of a message WITH attachments is "long" when it alone would
     *  fill most of the list (or 500+ characters); the picture's height
     *  does not count. */
    private fun hasLongText(row: MessageRow): Boolean {
        val body = row.msg.body.trim()
        if (body.isEmpty()) return false
        if (LongTextReader.isLong(body, 0, 0)) return true
        val listH = binding.msgList.height - binding.msgList.paddingTop - binding.msgList.paddingBottom
        val w = (binding.msgList.width * 0.8f).toInt()
        if (listH <= 0 || w <= 0) return false
        val paint = android.text.TextPaint(android.text.TextPaint.ANTI_ALIAS_FLAG).apply {
            textSize = android.util.TypedValue.applyDimension(
                android.util.TypedValue.COMPLEX_UNIT_SP, prefs.msgTextSp, resources.displayMetrics)
        }
        val h = android.text.StaticLayout.Builder.obtain(body, 0, body.length, paint, w).build().height
        return h > listH * 0.8f
    }

    /** Pick list for a message with several attachments, or long text plus
     *  attachments: compact rows, each with a sharp
     *  thumbnail decoded from the original file, and "Read text" first when
     *  the text is long. OK opens the row. */
    private fun chooseAttachment(row: MessageRow) {
        val navigation = viewportNavigation
        lifecycleScope.launch {
            val c = convoId
            val names = withContext(kotlinx.coroutines.Dispatchers.IO) {
                row.parts.filter { it.isVCard() }.mapNotNull { candidate ->
                    val part = repo.db.parts().visiblePart(c, candidate.id)
                    if (part == null || part.messageId != row.msg.id ||
                        part.filePath != candidate.filePath || !part.isVCard()) return@mapNotNull null
                    val name = readAttachmentCardName(part.filePath) ?: return@mapNotNull null
                    part.id to name
                }.toMap()
            }
            if (navigation == viewportNavigation && !isFinishing && convoId == c) {
                val current = currentVisibleRow(row)
                if (current != null && current.parts == row.parts && current.msg.body == row.msg.body &&
                    current.msg.filterCode.isEmpty()) {
                    showAttachmentChooser(current, names)
                } else {
                    DsmsToast.makeText(this@ThreadActivity, R.string.thread_message_unavailable,
                        Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun readAttachmentCardName(path: String): String? = try {
        val file = ComposeAttachments.ownedPart(this, path)
        val bytes = file?.inputStream()?.use(VCardPreviewPolicy::readBounded)
        bytes?.toString(Charsets.UTF_8)?.replace("\r\n", "\n")
            ?.replace("\n ", "")?.replace("\n\t", "")?.lineSequence()
            ?.firstOrNull { VCardPreviewPolicy.property(it).equals("FN", true) }
            ?.let(VCardPreviewPolicy::propertyValue)?.take(160)?.takeIf { it.isNotBlank() }
    } catch (_: Exception) { null }

    private fun showAttachmentChooser(row: MessageRow, cardNames: Map<Long, String>) {
        val dm = resources.displayMetrics
        val dp = { v: Int -> (v * dm.density).toInt() }
        val thumbPx = dp(48)
        val showText = hasLongText(row)
        // entries: -1 = read text, otherwise the part index
        val entries = (if (showText) listOf(-1) else emptyList()) + row.parts.indices
        fun label(i: Int): String {
            if (i < 0) return getString(R.string.read_text)
            val part = row.parts[i]
            return when {
                part.isImage() -> getString(R.string.attach_kind_image, i + 1)
                part.isVideo() -> getString(R.string.attach_kind_video, i + 1)
                part.isAudio() -> part.fileName.ifBlank { getString(R.string.attach_kind_audio, i + 1) }
                part.isVCard() -> cardNames[part.id]?.let { getString(R.string.attach_contact_named, it) }
                    ?: getString(R.string.attach_contact)
                else -> part.fileName.ifBlank { getString(R.string.attach_kind_file, i + 1) }
            }
        }
        val textColors = androidx.core.content.ContextCompat.getColorStateList(this, R.color.dialog_item_text)
        val adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = entries.size
            override fun getItem(p: Int): Any = entries[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, convert: View?, parent: android.view.ViewGroup): View {
                val rowView = (convert as? android.widget.LinearLayout) ?: android.widget.LinearLayout(this@ThreadActivity).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    minimumHeight = thumbPx + dp(8)
                    setPaddingRelative(dp(12), dp(4), dp(12), dp(4))
                    val img = android.widget.ImageView(this@ThreadActivity).apply {
                        clipToOutline = true
                        outlineProvider = object : android.view.ViewOutlineProvider() {
                            override fun getOutline(v: View, o: android.graphics.Outline) =
                                o.setRoundRect(0, 0, v.width, v.height, dp(8).toFloat())
                        }
                    }
                    addView(img, android.widget.LinearLayout.LayoutParams(thumbPx, thumbPx))
                    addView(android.widget.TextView(this@ThreadActivity).apply {
                        textSize = 15f
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                        isDuplicateParentStateEnabled = true
                        textColors?.let { setTextColor(it) }
                        setPaddingRelative(dp(10), 0, 0, 0)
                    }, android.widget.LinearLayout.LayoutParams(0,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                }
                val img = rowView.getChildAt(0) as android.widget.ImageView
                val tv = rowView.getChildAt(1) as android.widget.TextView
                val e = entries[p]
                tv.text = label(e)
                img.dispose()
                val part = row.parts.getOrNull(e)
                if (part != null && (part.isImage() || part.isVideo())) {
                    img.background = null
                    img.imageTintList = null
                    img.setPadding(0, 0, 0, 0)
                    img.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    // sharp: decoded from the original file at the thumbnail's
                    // exact pixel size, full colour
                    img.load(File(part.filePath)) {
                        size(thumbPx, thumbPx)
                        scale(coil.size.Scale.FILL)
                        precision(coil.size.Precision.EXACT)
                        allowRgb565(false)
                        if (part.isVideo()) videoFrameMillis(1000)
                    }
                } else {
                    img.setImageResource(when {
                        part == null -> R.drawable.ic_mail_line
                        part.isAudio() -> R.drawable.ic_headphones_small
                        part.isVCard() -> R.drawable.ic_person_small
                        else -> R.drawable.ic_paperclip_small
                    })
                    img.scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                    img.setPadding(dp(12), dp(12), dp(12), dp(12))
                    img.imageTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
                    img.background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(ThemeUtils.accentColor(this@ThreadActivity))
                        cornerRadius = dp(8).toFloat()
                    }
                }
                return rowView
            }
        }
        DsmsAlertBuilder(this)
            .setCustomTitle(Dialogs.title(this, getString(R.string.attachments_title)))
            .setAdapter(adapter) { _, which ->
                val e = entries[which]
                if (e < 0) {
                    lifecycleScope.launch {
                        val live = repo.db.messages().visibleById(convoId, row.msg.id)
                        if (live == null) DsmsToast.makeText(this@ThreadActivity,
                            R.string.thread_message_unavailable, Toast.LENGTH_SHORT).show()
                        else LongTextReader.show(
                            this@ThreadActivity, row.senderName.ifBlank { convo?.displayTitle() ?: "" }, live.body
                        )
                    }
                } else openAttachment(row, e)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openAttachment(row: MessageRow, index: Int) {
        val candidate = row.parts.getOrNull(index) ?: return
        val navigation = viewportNavigation
        lifecycleScope.launch {
            val visible = visibleAttachment(candidate) ?: return@launch
            // A visual viewer can show precise loading/error/retry state.
            // Audio and external actions must first acquire complete bytes.
            val part = if (visible.isImage() || visible.isVideo()) visible
                else VisibleAttachment.load(applicationContext, repo, convoId, visible, allowFiltered = filteredAccess)
            if (navigation != viewportNavigation || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                isFinishing || isDestroyed) return@launch
            if (part == null) DsmsToast.makeText(this@ThreadActivity, R.string.thread_attachment_unavailable,
                Toast.LENGTH_SHORT).show()
            else openVisibleAttachment(part)
        }
    }

    private fun mediaViewerIntent(partId: Long = -1L) =
        Intent(this, MediaViewerActivity::class.java).apply {
            putExtra(MediaViewerActivity.EXTRA_CONVO_ID, convoId)
            putExtra(ConversationPrivacy.EXTRA_SECURE_SOURCE, privacy.protectsContent())
            putExtra(MediaViewerActivity.EXTRA_PART_ID, partId)
            if (filteredAccess && convo?.let { it.filtered && !it.walled } == true) {
                putExtra(MediaViewerActivity.EXTRA_FILTERED_OWNER, mediaRouteOwner)
                putExtra(MediaViewerActivity.EXTRA_FILTERED_GRANT, FilteredMediaAccess.issue(convoId, mediaRouteOwner))
            }
        }

    private fun openVisibleAttachment(part: com.shomer.messages.data.PartEntity) {
        if (part.isImage() || part.isVideo()) {
            startActivity(mediaViewerIntent(part.id))
            return
        }
        if (part.isAudio()) {
            // in-app playback: deterministic on every phone, no chooser lottery
            com.shomer.messages.ui.AudioPlayerDialog.show(
                this, part.filePath, part.fileName,
                onOpenExternal = { openPartExternally(part) },
                onSave = { savePart(part) }
            )
            return
        }
        // vCards and other files: hand off to the system app for that type
        val mime = if (part.isVCard()) "text/x-vcard"
            else if (part.mimeType == DocumentAttachmentPolicy.BINARY)
                DocumentAttachmentPolicy.extensionOf(part.fileName)?.let {
                    android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(it)
                } ?: part.mimeType
            else part.mimeType
        val openLabel = when {
            part.isVCard() -> getString(R.string.open_in_contacts)
            part.isAudio() -> getString(R.string.open_in_player)
            else -> getString(R.string.open)
        }
        DsmsAlertBuilder(this)
            .setTitle(part.fileName)
            .setItems(arrayOf(openLabel, getString(R.string.save))) { _, which ->
                when (which) {
                    0 -> openPartExternally(part, mime)
                    1 -> savePart(part)
                }
            }.show()
    }

    private fun cancelWaitingRetry(id: Long) {
        lifecycleScope.launch {
            if (!repo.cancelAutomaticRetry(id)) {
                DsmsToast.makeText(this@ThreadActivity, R.string.auto_retry_no_longer_waiting,
                    Toast.LENGTH_SHORT).show()
            }
            com.shomer.messages.util.AutoRetry.sweep(this@ThreadActivity)
        }
    }

    private fun retryScheduledAlarm(id: Long) {
        lifecycleScope.launch {
            val result = repo.retryScheduleAlarm(id)
            val text = when (result) {
                Repo.ScheduleAlarmRetry.REGISTERED -> R.string.status_scheduled
                Repo.ScheduleAlarmRetry.PAST_DUE -> R.string.status_schedule_missed
                Repo.ScheduleAlarmRetry.UNAVAILABLE -> R.string.schedule_alarm_retry_failed
            }
            DsmsToast.makeText(this@ThreadActivity, text, Toast.LENGTH_LONG).show()
        }
    }

    private fun holdMessage(row: MessageRow) {
        if (row.isSystemLine || publishedWindowPolicy == null || !binding.msgList.isShown ||
            rows.none { it.msg.id == row.msg.id }) return
        if (selecting) { selectionActionsDialog(); return }
        val navigation = viewportNavigation
        lifecycleScope.launch {
            val current = currentVisibleRow(row) ?: return@launch
            if (navigation == viewportNavigation && hasWindowFocus()) holdVisibleMessage(current)
        }
    }

    private fun holdVisibleMessage(row: MessageRow) {
        val m = row.msg
        val items = ArrayList<Pair<String, () -> Unit>>()
        if (m.mmsIncomplete) items += getString(R.string.mms_retry_local) to { retryLocalMms(m.id) }
        items += getString(R.string.select_messages) to { enterSelection(row) }

        when (m.status) {
            MsgStatus.FAILED, MsgStatus.RETRYING -> {
                items += getString(R.string.retry) to { lifecycleScope.launch { repo.retry(m.id) } }
                if (m.status == MsgStatus.RETRYING) {
                    items += getString(R.string.auto_retry_cancel) to { cancelWaitingRetry(m.id) }
                } else {
                    items += getString(R.string.retry_on_service) to {
                        com.shomer.messages.util.AutoRetry.add(this, m.id)
                    }
                }
            }
            MsgStatus.SENDING, MsgStatus.COMPRESSING -> if (m.dispatchToken.isEmpty()) {
                items += getString(R.string.cancel_sending) to {
                    lifecycleScope.launch {
                        if (!repo.cancelSending(m.id)) {
                            DsmsToast.makeText(this@ThreadActivity, R.string.send_already_started, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            MsgStatus.CANCELED, MsgStatus.SEND_INTERRUPTED -> items += getString(R.string.resend) to { lifecycleScope.launch { repo.retry(m.id) } }
            MsgStatus.SCHEDULED, MsgStatus.SCHEDULE_MISSED, MsgStatus.SCHEDULE_ALARM_FAILED -> {
                if (m.status == MsgStatus.SCHEDULE_ALARM_FAILED) {
                    items += getString(R.string.schedule_retry_alarm) to { retryScheduledAlarm(m.id) }
                }
                items += getString(R.string.send_now) to { lifecycleScope.launch { repo.sendScheduledNow(m.id) } }
                items += getString(R.string.cancel_schedule) to { lifecycleScope.launch { repo.cancelScheduled(m.id) } }
            }
        }

        if (m.body.isNotBlank()) {
            items += getString(R.string.act_copy) to { ElementActions.copy(this, m.body) }
        }
        items += getString(R.string.forward) to { forward(row) }
        items += getString(R.string.remind_me) to { remindAbout(row) }
        if (m.status == MsgStatus.SEND_UNCONFIRMED) {
            items += getString(R.string.message_options) to {
                DsmsAlertBuilder(this).setMessage(R.string.send_unconfirmed_explanation)
                    .setPositiveButton(android.R.string.ok, null).show()
            }
        }
        if (row.parts.isNotEmpty()) {
            val openLabel = if (row.parts.size > 1) getString(R.string.attachments_n, row.parts.size)
                else getString(R.string.open)
            items += openLabel to {
                if (row.parts.size > 1) chooseAttachment(row) else openAttachment(row, 0)
            }

            // already saves every part; the label just owns up to it now
            items += getString(
                if (row.parts.size > 1) R.string.save_all_attachments else R.string.save_attachment
            ) to {
                row.parts.forEach { savePart(it) }
            }
        }
        items += (if (m.locked) getString(R.string.unlock) else getString(R.string.lock)) to {
            lifecycleScope.launch { repo.db.messages().setLocked(m.id, !m.locked); ChangeBus.ping() }
        }
        items += getString(R.string.details) to { details(row) }
        items += getString(R.string.delete) to { deleteMessage(m) }

        row.elements.forEach { e ->
            items += ElementActions.label(this, e) to { ElementActions.show(this, e) { n -> messageNumber(n) } }
        }
        // reactions present (only when Show reactions is on): View reactions
        // leads the menu, so it is the row that starts focused
        val menu = MessageReactions.withViewReactionsFirst(
            items, row.reactions.isNotEmpty(),
            getString(R.string.view_reactions) to { showReactions(row) }
        )

        DsmsAlertBuilder(this)
            .setCustomTitle(Dialogs.title(this, getString(R.string.message_options)))
            .setItems(menu.map { it.first }.toTypedArray()) { _, which ->
                lifecycleScope.launch {
                    val current = currentVisibleRow(row) ?: return@launch
                    // An old menu cannot invoke a raw text/attachment/element
                    // action after the policy changed the message projection.
                    if (current.msg.body == row.msg.body && current.msg.filterCode == row.msg.filterCode &&
                        current.parts == row.parts && current.elements == row.elements) menu[which].second()
                }
            }
            .show()
    }

    private fun remindAbout(row: MessageRow) {
        RemindMe.pick(this, convoId, row.msg.id)
    }

    private fun deleteMessage(m: MessageEntity) {
        val doDelete = { lifecycleScope.launch { repo.deleteMessage(m.id) }; Unit }
        if (m.locked) {
            DsmsAlertBuilder(this).destructive()
                .setMessage(R.string.delete_locked_confirm)
                .setPositiveButton(R.string.delete) { _, _ -> doDelete() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        } else {
            DsmsAlertBuilder(this).destructive()
                .setMessage(R.string.delete_message_confirm)
                .setPositiveButton(R.string.delete) { _, _ -> doDelete() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun details(row: MessageRow) {
        val m = row.msg
        val sb = StringBuilder()
        val recipients = m.address.split('|').filter { it.isNotBlank() }.distinct()
        if (m.isMine) {
            sb.append(getString(R.string.detail_to)).append(": ")
                .append(recipients.joinToString(", ")).append('\n')
            if (recipients.size > 1 && m.dispatchMode >= 0) {
                sb.append(getString(if (m.dispatchMode == GroupMode.BROADCAST)
                    R.string.details_send_separately else R.string.details_group_conversation)).append('\n')
            }
        } else {
            sb.append(getString(R.string.detail_from)).append(": ").append(row.senderName).append('\n')
        }
        sb.append(getString(R.string.detail_date)).append(": ").append(Formatters.full(m.date)).append('\n')
        if (!m.isMine && m.telephonyId != null) {
            // sender-side timestamp, read on demand from the provider row.
            // SMS: date_sent (millis, 0 when the carrier didn't supply it).
            // MMS: the row's date IS the PDU Date header (sender-side,
            // seconds) and our m.date came from it, so there's nothing
            // extra to show — SMS only.
            if (!m.telephonyIsMms) {
                var sentAt = 0L
                try {
                    contentResolver.query(
                        android.provider.Telephony.Sms.CONTENT_URI,
                        arrayOf(android.provider.Telephony.Sms.DATE_SENT),
                        "_id = ?", arrayOf(m.telephonyId.toString()), null
                    )?.use { c -> if (c.moveToFirst()) sentAt = c.getLong(0) }
                } catch (_: Exception) {}
                if (sentAt > 0 && kotlin.math.abs(sentAt - m.date) > 2000) {
                    sb.append(getString(R.string.detail_sent_at)).append(": ")
                        .append(Formatters.full(sentAt)).append('\n')
                }
            }
        }
        if (m.isMine) {
            sb.append(getString(R.string.detail_status)).append(": ")
                .append(Sender.statusLabel(this, m.status)).append('\n')
            if (m.recipientStatuses.isNotBlank()) {
                // the field carries two formats: numeric per-recipient statuses
                // (SMS broadcast) and D/R letters (MMS reports).
                // Own-number entries are filtered: new sends no longer create
                // them, and old messages that carry one (user report: "the
                // sender's number shows in message details") stay clean.
                val own = repo.ownNumbersForDisplay()
                m.recipientStatuses.split(",").filter { it.contains("=") }
                    .filterNot { it.substringBeforeLast("=") in own }
                    .forEach { e ->
                    val addr = e.substringBeforeLast("=")
                    val vRaw = e.substringAfterLast("=")
                    val label = when (vRaw) {
                        "R" -> Sender.statusLabel(this, MsgStatus.READ_BY_RECIPIENT)
                        "D" -> Sender.statusLabel(this, MsgStatus.DELIVERED)
                        else -> Sender.statusLabel(this, vRaw.toIntOrNull() ?: 0)
                    }
                    sb.append("  ").append(addr).append(": ").append(label).append('\n')
                }
            }
        }
        if (m.locked) sb.append(getString(R.string.detail_locked)).append('\n')
        if (row.reactions.isNotEmpty()) {
            sb.append('\n').append(getString(R.string.view_reactions)).append('\n')
            val you = getString(R.string.reaction_you)
            for (r in row.reactions) {
                val who = if (r.isMine) you else r.senderName
                sb.append(getString(R.string.reaction_from, who, r.emoji)).append('\n')
            }
        }
        DsmsAlertBuilder(this)
            .setTitle(R.string.details)
            .setMessage(sb.toString().trim())
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showReactions(row: MessageRow) {
        val you = getString(R.string.reaction_you)
        val lines = row.reactions.joinToString("\n") {
            getString(R.string.reaction_from, if (it.isMine) you else it.senderName, it.emoji)
        }
        DsmsAlertBuilder(this)
            .setTitle(R.string.view_reactions)
            .setMessage(lines)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun forward(row: MessageRow) {
        ChatTargetPicker.show(
            this, getString(R.string.forward_to),
            onNew = { forwardManyToNew(listOf(row), exit = false) },
            onPickMany = { chats -> forwardToChats(listOf(row), chats, exit = false) },
        ) { chat -> forwardToChats(listOf(row), listOf(chat), exit = false) }
    }

    // ---------------- chat background ----------------

    /** The chat background as one opaque color, for contrast decisions.
     *  Mirrors applyChatBackground; photo backgrounds report a mid grey. */
    /** The effective chat background value for THIS conversation, with the
     *  dark-theme rule applied in one place so the two consumers can't drift:
     *  dark = "same as light" uses the light choice (color or picture) —
     *  UNLESS the light choice is App default, in which case the DARK app
     *  default applies. Per-conversation values resolve before any of this. */
    private fun resolvedChatBg(): String {
        val own = prefs.chatBgOwn(convoId)?.takeIf { it.isNotBlank() }
        val globalLight = prefs.chatBg(-1L)
        var v = own ?: globalLight
        if (ThemeUtils.isNight(this)) {
            v = when (val d = prefs.darkChatBg) {
                // "same as light": every chat gets the DARK app default —
                // UNLESS this chat has its own custom light background (then
                // only THIS chat carries it), or the GENERAL light background
                // is custom (then it carries everywhere)
                "same" -> own ?: globalLight.takeIf { it.isNotBlank() } ?: ""
                "default" -> ""
                else -> d
            }
            if (v.isBlank() &&
                (prefs.messageStyle == "plain" || prefs.messageStyle == "accentbar")
            ) {
                // dark counterpart of the card-style default backdrop
                v = "#1B1B1E"
            }
            // full themes: their own page colour instead of the grey defaults
            if ((v == "#1B1B1E" || v.isBlank()) && ThemeUtils.palette(this) != null) v = ""
        } else if (v.isBlank() &&
            (prefs.messageStyle == "plain" || prefs.messageStyle == "accentbar")
        ) {
            // card styles read as white squares over a very light grey
            v = "#F2F2F3"
        }
        if (!ThemeUtils.isNight(this) && v == "#F2F2F3" && ThemeUtils.palette(this) != null) v = ""
        com.shomer.messages.util.ThemeDebug
            .dump(this, "thread convo=$convoId", convoId, v)
        return v
    }

    private fun currentBackdropColor(): Int {
        val v = resolvedChatBg()
        val night = ThemeUtils.isNight(this)
        return when {
            v.isBlank() -> ThemeUtils.palette(this)?.page
                ?: if (night) 0xFF0B2545.toInt() else 0xFFD9E6F2.toInt()
            v.startsWith("#") ->
                try { android.graphics.Color.parseColor(v) }
                catch (_: Exception) { if (night) 0xFF0B2545.toInt() else 0xFFD9E6F2.toInt() }
            else -> 0xFF888888.toInt()
        }
    }

    /** All presentation settings used by MessageAdapter; evaluate on a style
     * event at authorized publication, not for every inbound message. */
    private fun rowStyleSignature(): List<Any> = listOf(
        prefs.theme, ThemeUtils.themeGeneration, ThemeUtils.isNight(this),
        ThemeUtils.accentColor(this), ThemeUtils.tintColor(this),
        prefs.messageStyle, prefs.msgTextSp, prefs.timeTextSp, prefs.thumbMaxDp,
        prefs.sentColored, prefs.sentColor, prefs.colorIncoming, prefs.incomingColor,
        prefs.groupMemberColors, ThemeUtils.densityPad(this), prefs.focusStrokeDp,
        currentBackdropColor(), resources.displayMetrics.densityDpi,
        resources.configuration.fontScale, java.util.Locale.getDefault(),
        java.util.TimeZone.getDefault().id, android.text.format.DateFormat.is24HourFormat(this)
    )

    private fun requestAuthorizedStyleRefresh() {
        styleRefreshRequested = true
        if (::adapter.isInitialized) onDataChanged()
    }

    private fun applyChatBackground() {
        val v = resolvedChatBg()
        when {
            v.isBlank() -> {
                binding.chatBackdrop.visibility = View.GONE
            }
            v.startsWith("#") -> {
                binding.chatBackdrop.setImageDrawable(null)
                binding.chatBackdrop.colorFilter = null
                binding.chatBackdrop.setBackgroundColor(android.graphics.Color.parseColor(v))
                binding.chatBackdrop.visibility = View.VISIBLE
            }
            else -> {
                binding.chatBackdrop.background = null
                binding.chatBackdrop.load(File(v))
                // slight dim so bubbles stay readable over busy photos
                binding.chatBackdrop.setColorFilter(0x2E000000)
                binding.chatBackdrop.visibility = View.VISIBLE
            }
        }
        requestAuthorizedStyleRefresh()
    }

    override fun applyBackgroundForCurrent() { applyChatBackground() }

    override fun startPicturePickerForBackground(convoId: Long) {
        try {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
            }
            startActivityForResult(i, REQ_CHAT_BG)
        } catch (_: Exception) {
            com.shomer.messages.ui.DsmsToast.makeText(this, R.string.no_file_picker,
                android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun savePart(candidate: com.shomer.messages.data.PartEntity) {
        lifecycleScope.launch {
            val part = VisibleAttachment.load(applicationContext, repo, convoId, candidate, allowFiltered = filteredAccess)
            if (part == null) {
                DsmsToast.makeText(this@ThreadActivity, R.string.thread_attachment_unavailable, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val loc = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Saver.save(this@ThreadActivity, File(part.filePath), part.fileName, part.mimeType) }
            com.shomer.messages.ui.DsmsToast.makeText(
                this@ThreadActivity,
                if (loc != null) getString(R.string.saved_to, loc) else getString(R.string.save_failed),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    // ============================== thread options ==============================

    private fun threadOptions() {
        val c = convo ?: return
        lifecycleScope.launch { threadOptionsInner(c) }
    }

    private suspend fun threadOptionsInner(c: ConversationEntity) {
        val hasMedia = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try { repo.db.messages().mediaCountForConvo(c.id) > 0 } catch (_: Exception) { true }
        }
        val items = ArrayList<Pair<String, () -> Unit>>()
        // what is for the message being written comes first
        items += getString(R.string.softkey_attach) to { pickAttachment() }
        items += clearText?.entry().orEmpty()
        items += getString(R.string.attach_menu_record) to { recordAudioAttachment() }
        clipboardText()?.takeIf { it.isNotBlank() }?.let { clip ->
            val glimpse = clip.trim().replace(Regex("\\s+"), " ")
            items += getString(R.string.paste_glimpse,
                if (glimpse.length > 40) glimpse.take(40).trimEnd() + "\u2026" else glimpse) to {
                if (!composeMode) enterComposeMode()
                AttachOrPaste.paste(binding.composeInput, clip)
            }
        }
        if (prefs.pendingThreadShare(c.id) != null) {
            items += getString(R.string.thread_share_pending) to { applySharedContent(c) }
        }
        // drafts first (Back is backspace while typing, so it can't ask)
        if (hasUnsent()) {
            items += getString(R.string.draft_save_exit) to { saveDraftAndExit() }
            items += getString(R.string.draft_discard_item) to { discardDraft() }
        }
        // SAME item set and order as the list's long-press menu (user rule:
        // the two menus mirror each other) — except list-only actions like
        // "Select conversations", which have no meaning inside a thread.
        // the notes chat has no number: no call / contact / block /
        // schedule / mark unread
        val isNotes = com.shomer.messages.data.NotesChat.isNotes(c)
        if (!c.isGroup && !isNotes) {
            val addr = c.addressList().firstOrNull().orEmpty()
            val lookupUri = com.shomer.messages.util.ContactsHelper
                .lookupContactUri(this, addr)
            if (lookupUri != null) {
                items += getString(R.string.view_contact) to {
                    try { startActivity(Intent(Intent.ACTION_VIEW, lookupUri)) } catch (_: Exception) {}
                }
            } else if (addr.isNotBlank()) {
                items += getString(R.string.add_to_contacts) to { addToContactsDialog(addr) }
            }
        }
        if (c.isGroup) {
            items += getString(
                if (c.customName.isBlank()) R.string.name_group else R.string.rename_group
            ) to { nameGroupDialog(c) }
        }
        items += (if (c.pinned) getString(R.string.unpin) else getString(R.string.pin)) to {
            lifecycleScope.launch {
                repo.db.conversations().setPinned(c.id, !c.pinned); ChangeBus.ping()
                refreshConvoState()
            }
        }
        items += (if (c.archived) getString(R.string.unarchive) else getString(R.string.archive)) to {
            lifecycleScope.launch {
                repo.db.conversations().setArchived(c.id, !c.archived); ChangeBus.ping()
                refreshConvoState()
            }
        }
        if (!isNotes && !c.hidden) items += ConvoMenus.hideEntry(this, repo, c, onHidden = { finish() })
        if (!isNotes) items += getString(R.string.block_and_menu) to { blockAndMenu(c) }
        if (c.isGroup) {
            items += getString(R.string.participants_title, c.addressList().size) to {
                GroupParticipants.show(this, c)
            }
        }
        if (hasMedia) items += getString(R.string.view_media) to {
            startActivity(mediaViewerIntent())
        }
        if (!isNotes) items += getString(R.string.schedule_send) to { scheduleSend() }
        items += getString(R.string.remind_me) to {
            RemindMe.pick(this, convoId, -1L)
        }
        if (!isNotes) items += getString(R.string.mark_unread) to {
            lifecycleScope.launch {
                repo.markNewestLocallyUnread(convoId)
                repo.refreshConversation(convoId)
                ChangeBus.ping()
                finish()
            }
        }
        items += getString(R.string.delete_thread) to { deleteThreadFlow(c) }

        DsmsAlertBuilder(this)
            .setCustomTitle(Dialogs.title(this, c.displayTitle()))
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .show()
    }

    /** Same dialog as the list menu: name or rename a group. */
    private fun nameGroupDialog(c: ConversationEntity) {
        val input = android.widget.EditText(this).apply {
            setText(c.customName)
            hint = getString(R.string.name_group_short_hint)
            setSingleLine(true)
        }
        val wrap = Dialogs.inputPanel(this, input, getString(R.string.name_group_hint))
        DsmsAlertBuilder(this)
            .setTitle(R.string.name_group)
            .setView(wrap)
            .setPositiveButton(R.string.save) { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                lifecycleScope.launch {
                    repo.db.conversations().setCustomName(c.id, name)
                    refreshConvoState()
                    ChangeBus.ping()
                }
                com.shomer.messages.ui.DsmsToast.makeText(this,
                    if (name.isBlank()) R.string.group_name_removed else R.string.group_name_set,
                    Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Same dialog as the list menu: create-new or add-to-existing; email
     *  addresses land in the contact's EMAIL field, not the number field. */
    private fun addToContactsDialog(address: String) {
        val labels = arrayOf(
            getString(R.string.contact_create_new),
            getString(R.string.contact_add_existing)
        )
        val field = if (address.contains("@"))
            android.provider.ContactsContract.Intents.Insert.EMAIL
        else android.provider.ContactsContract.Intents.Insert.PHONE
        DsmsAlertBuilder(this)
            .setTitle(address)
            .setItems(labels) { _, which ->
                try {
                    if (which == 0) {
                        startActivity(Intent(Intent.ACTION_INSERT).apply {
                            type = android.provider.ContactsContract.Contacts.CONTENT_TYPE
                            putExtra(field, address)
                        })
                    } else {
                        startActivity(Intent(Intent.ACTION_INSERT_OR_EDIT).apply {
                            type = android.provider.ContactsContract.Contacts.CONTENT_ITEM_TYPE
                            putExtra(field, address)
                        })
                    }
                } catch (_: Exception) {}
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Notification and blocking controls shared with the inbox. */
    private fun blockAndMenu(c: ConversationEntity) {
        ConvoMenus.notifications(this, repo, c,
            onChanged = { refreshConvoState() })
    }

    /** Sound, background, style and colors for this look. */
    private fun customizeMenu() {
        val items = arrayListOf<Pair<String, () -> Unit>>(
            getString(R.string.chat_background) to {
                com.shomer.messages.ui.ChatBackground
                    .show(this, prefs, convoId, this)
            },
            getString(R.string.pref_message_style) to { pickMessageStyle() },
            getString(R.string.pref_message_color) to { messageColorDialog() }
        )
        DsmsAlertBuilder(this)
            .setTitle(R.string.customize_menu)
            .setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }
            .show()
    }

    private fun pickMessageStyle() {
        val values = resources.getStringArray(R.array.style_values)
        val labels = resources.getStringArray(R.array.style_entries)
        val current = values.indexOf(prefs.messageStyle).coerceAtLeast(0)
        DsmsAlertBuilder(this)
            .setTitle(R.string.pref_message_style)
            .setSingleChoiceItems(labels, current) { d, w ->
                d.dismiss()
                androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
                    .edit().putString("message_style", values[w]).apply()
                applyChatBackground()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Sent / incoming coloring toggles; enabling one opens its color chooser. */
    private fun messageColorDialog() {
        val sp = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }
        val column = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        fun addSwitch(labelRes: Int, key: String, default: Boolean, chooser: () -> Unit) {
            val sw = androidx.appcompat.widget.SwitchCompat(this).apply {
                text = getString(labelRes)
                textSize = 15f
                isChecked = sp.getBoolean(key, default)
                setPadding(dp(8), dp(12), dp(8), dp(12))
                isFocusable = true
                setOnCheckedChangeListener { _, on ->
                    sp.edit().putBoolean(key, on).apply()
                    requestAuthorizedStyleRefresh()
                    if (on) chooser()
                }
            }
            column.addView(sw)
        }
        addSwitch(R.string.pref_sent_colored, "sent_colored", true) {
            com.shomer.messages.ui.ChatBackground.chooseColor(
                this, topOptionRes = R.string.sent_color_accent,
                onTop = {
                    prefs.sentColor = ""
                    requestAuthorizedStyleRefresh()
                }
            ) { hex -> prefs.sentColor = hex; requestAuthorizedStyleRefresh() }
        }
        addSwitch(R.string.pref_color_incoming, "color_incoming", false) {
            com.shomer.messages.ui.ChatBackground.chooseColor(
                this, topOptionRes = R.string.incoming_color_accent,
                onTop = {
                    prefs.incomingColor = "accent"
                    requestAuthorizedStyleRefresh()
                }
            ) { hex -> prefs.incomingColor = hex; requestAuthorizedStyleRefresh() }
        }
        if (convo?.isGroup == true) {
            addSwitch(R.string.pref_group_colors, "group_member_colors", false) {}
        }
        DsmsAlertBuilder(this)
            .setTitle(R.string.pref_message_color)
            .setView(android.widget.ScrollView(this).apply { addView(column) })
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** Re-read the conversation and refresh the top-bar badges. */
    private fun refreshConvoState() {
        lifecycleScope.launch {
            repo.db.conversations().byId(convoId)?.let {
                convo = it
                updateNotifStatusIcon(it)
            }
        }
    }


    private fun scheduleSend() {
        if (submitting || !draftEditable) return
        val text = binding.composeInput.text?.toString().orEmpty()
        if (text.isBlank()) {
            DsmsToast.makeText(this, R.string.schedule_needs_text, Toast.LENGTH_SHORT).show()
            return
        }
        if (pendingAttachments.isNotEmpty() || stagingJob?.isActive == true) {
            DsmsToast.makeText(this, R.string.schedule_remove_attachments, Toast.LENGTH_SHORT).show()
            return
        }
        ScheduleTimePicker.show(this) { at -> submitDraft(at) }
    }

    private fun deleteThreadFlow(c: ConversationEntity) {
        lifecycleScope.launch {
            val locked = repo.db.messages().lockedCount(c.id)
            if (locked > 0) {
                DsmsAlertBuilder(this@ThreadActivity).destructive()
                    .setTitle(R.string.delete_thread)
                    .setMessage(getString(R.string.delete_thread_locked, locked))
                    .setPositiveButton(R.string.delete_all) { _, _ ->
                        lifecycleScope.launch { if (repo.deleteThread(c.id, true)) finish() }
                    }
                    .setNeutralButton(R.string.keep_locked) { _, _ ->
                        lifecycleScope.launch { if (repo.deleteThread(c.id, false)) finish() }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            } else {
                DsmsAlertBuilder(this@ThreadActivity).destructive()
                    .setMessage(getString(R.string.delete_thread_confirm, c.displayTitle()))
                    .setPositiveButton(R.string.delete) { _, _ ->
                        lifecycleScope.launch { if (repo.deleteThread(c.id, true)) finish() }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }
}
