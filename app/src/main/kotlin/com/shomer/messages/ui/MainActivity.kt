package com.shomer.messages.ui

import android.Manifest
import android.app.Activity
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.provider.Telephony
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.Lifecycle
import androidx.room.invalidationTrackerFlow
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.shomer.messages.R
import com.shomer.messages.data.ChangeBus
import com.shomer.messages.data.ConversationEntity
import com.shomer.messages.data.DatabaseRecovery
import com.shomer.messages.data.Repo
import com.shomer.messages.util.ContactsHelper
import com.shomer.messages.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : BaseActivity(), com.shomer.messages.ui.ChatBackground.Host {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: ConversationAdapter
    private lateinit var repo: Repo
    private val inboxSchedule by lazy { androidx.lifecycle.ViewModelProvider(this)[InboxScheduleDraft::class.java] }
    private var inboxScheduleDialog: AlertDialog? = null
    private var inboxSchedulePicking = false
    private var onboardingPermissionsPending = false
    private var scroller: DpadScroller? = null
    private var databaseReady = false
    private val chatRouteState by lazy {
        androidx.lifecycle.ViewModelProvider(this)[InboxChatRouteState::class.java]
    }
    private var pendingChatRoute: ChatRouteTickets.Request?
        get() = chatRouteState.pending
        set(value) { chatRouteState.pending = value }
    private var chatLaunchInFlight = false
    private var openDatabaseJob: kotlinx.coroutines.Job? = null
    private val reminderListRequest = ReminderListRequest()
    private val changeListener: () -> Unit = { loadConversations() }
    private var inboxStarted = false
    private var inboxObserver: Job? = null
    private var inboxEpoch = 0L
    private var blockedJob: Job? = null
    private var blockedWaiting: List<ConversationEntity>? = null
    private var photoRevision = Long.MIN_VALUE

    private fun observeInbox() {
        if (inboxObserver != null) return
        inboxObserver = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Durable changes do not depend on a delayed manual ping.
                repo.db.invalidationTrackerFlow("conversations", "messages", "parts").collect {
                    loadConversations()
                }
            }
        }
    }
    /** the next list load lands on the top row. Armed on
     *  launch and whenever a conversation (or New message) is opened, so
     *  coming back shows the newest chats; consumed by that one load. */
    private var scrollTopOnNextLoad = true
    private val savedInboxViewport = InboxViewportRestore<android.os.Parcelable>()
    /** Instead of "always back to the top" after a chat:
     *  the chat just left keeps the cursor. If it moved to the top (a
     *  message sent / arrived), the list goes to the top with it; if it
     *  stayed where it was, the list stays put. Followed for the loads in
     *  the first few seconds after returning (the chat's new snippet may
     *  land a moment later). */
    private var followConvoId: Long? = null
    private var followUntil = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ChatNavigation.mainCreated(this)
        ChatNavigation.consume(intent)?.let { pendingChatRoute = it }
        if (savedInstanceState != null) {
            onboardingPermissionsPending = savedInstanceState.getBoolean("onboarding_permissions_pending")
            if (savedInstanceState.containsKey("background_conversation")) {
                bgTargetConvoId = savedInstanceState.getLong("background_conversation")
            }
            savedInboxViewport.remember(
                savedInstanceState.getParcelable("chat_list_state"),
                savedInstanceState.getLong("chat_list_focused_id", RecyclerView.NO_ID)
            )
            scrollTopOnNextLoad = false
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        repo = Repo.get(this)
        // Sort and Filter left the Options menu; nothing can
        // set them any more, so a value saved earlier must not stay stuck
        if (prefs.sortMode != "recent") prefs.sortMode = "recent"
        if (prefs.filterMode != "all") prefs.filterMode = "all"

        adapter = ConversationAdapter(
            onOpen = { c ->
                if (selectingConvos) toggleConvoSelection(c.id) else openThread(c.id)
            },
            onOptions = { c ->
                if (selectingConvos) convoSelectionActions() else convoOptions(c)
            },
            isSelected = { id -> selectingConvos && id in selectedConvoIds },
            hasScheduled = { id -> id in scheduledConvoIds }
        )
        // steady scrolling (one scroll at a time, extra rows
        // laid out) and no change cross-fade, so the highlight stays put
        binding.convoList.layoutManager = SteadyLinearLayoutManager(this)
        binding.convoList.adapter = adapter
        (binding.convoList.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)
            ?.supportsChangeAnimations = false
        // rows are separate rounded cards now, no hairline divider
        binding.convoList.isFocusable = true
        scroller = DpadScroller(
            binding.convoList, subScrollTallItems = false, lineStepPx = { 60 },
            maxStep = 2,
            onEdge = { down ->
                if (down) {
                    true // bottom: stay put
                } else {
                    // top: selection bar first when it's showing, then the
                    // filter banner when a filter is active, then the header
                    if (selectingConvos && binding.mainSelectionBar.isShown) {
                        binding.btnSelCancelMain.requestFocus()
                    } else if (binding.filterChip.isShown) {
                        enterChip()
                    } else {
                        enterHeader()
                    }
                    true
                }
            }
        )

        // header icons are hidden (GONE) now; the soft keys do
        // New / Options. Listeners kept so nothing else has to change.
        binding.btnSettings.setOnClickListener { optionsMenu() }
        binding.btnCompose.setOnClickListener { scrollTopOnNextLoad = true; followConvoId = null; startActivity(Intent(this, ComposeActivity::class.java)) }
        binding.gateButton.setOnClickListener { requestDefaultSmsRole() }

        binding.searchInput.setOnTouchListener { v, _ ->
            v.isFocusable = true
            (v as android.widget.EditText).isFocusableInTouchMode = true
            false // let the tap proceed normally: focus + keyboard
        }
        binding.searchInput.setOnEditorActionListener { v, _, _ ->
            val q = v.text?.toString()?.trim().orEmpty()
            if (q.isNotEmpty()) {
                startActivity(Intent(this, SearchActivity::class.java).putExtra("query", q))
            }
            true
        }

        softkeys = Softkeys(this, binding.softkeyBar)
        setupDefaultSoftkeys()
        ThemeUtils.applyFocusHighlightRound(binding.btnSettings, binding.btnCompose)
        ThemeUtils.applyButtonFocus(binding.gateButton)
        ThemeUtils.applyFocusHighlight(binding.searchInput)
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
                inboxSchedule.state.collect { state ->
                    when (state?.stage) {
                        InboxScheduleDraft.Stage.EDITING -> showInboxScheduleDraft()
                        InboxScheduleDraft.Stage.FAILED -> {
                            DsmsToast.makeText(this@MainActivity, R.string.sched_not_queued_edit,
                                android.widget.Toast.LENGTH_SHORT).show()
                            inboxSchedule.retryEditing()
                            showInboxScheduleDraft()
                        }
                        InboxScheduleDraft.Stage.ACCEPTED -> {
                            inboxSchedule.close()
                            DsmsToast.makeText(this@MainActivity, R.string.sched_queued,
                                android.widget.Toast.LENGTH_SHORT).show()
                        }
                        else -> Unit
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("onboarding_permissions_pending", onboardingPermissionsPending)
        bgTargetConvoId?.let { outState.putLong("background_conversation", it) }
        outState.putParcelable("chat_list_state", binding.convoList.layoutManager?.onSaveInstanceState())
        val focusedId = binding.convoList.focusedChild
            ?.let(binding.convoList::getChildViewHolder)?.itemId ?: RecyclerView.NO_ID
        outState.putLong("chat_list_focused_id", focusedId)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        openDatabaseJob?.cancel()
        openDatabaseJob = null
        scroller?.cancelPendingFocus()
        // Arrivals already displayed while foregrounded must not cause a later jump.
        val arrivals = getSharedPreferences("arrivals", MODE_PRIVATE)
        arrivals.edit().putLong("list_seen", arrivals.getLong("generation", 0L)).apply()
        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        inboxStarted = true
        ChangeBus.register(changeListener)
        if (databaseReady) observeInbox()
    }

    override fun onStop() {
        inboxStarted = false
        inboxEpoch++
        blockedWaiting = null
        reminderListRequest.invalidate()
        super.onStop()
        ChangeBus.unregister(changeListener)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingChatRoute = ChatNavigation.consume(intent)
        chatLaunchInFlight = false
        dispatchChatRoute()
    }

    internal fun acceptChatRoute(request: ChatRouteTickets.Request) {
        // The first queued launch owns the current event loop. A later route
        // supersedes only a not-yet-dispatched request.
        pendingChatRoute = request
        dispatchChatRoute()
    }

    private fun dispatchChatRoute() {
        if (!databaseReady || !isDefaultSmsApp() || chatLaunchInFlight || isFinishing || isDestroyed) return
        binding.root.post {
            if (!databaseReady || !isDefaultSmsApp() || chatLaunchInFlight || isFinishing ||
                isDestroyed || !hasWindowFocus()) return@post
            val request = pendingChatRoute ?: return@post
            pendingChatRoute = null
            if (!ChatNavigation.current(request)) return@post
            chatLaunchInFlight = true
            followConvoId = request.route.conversation
            try { ChatNavigation.launchFromMain(this, request) }
            catch (_: Exception) { chatLaunchInFlight = false }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::binding.isInitialized) dispatchChatRoute()
    }

    override fun onResume() {
        super.onResume()
        chatLaunchInFlight = false
        checkDatabaseAndResume()
    }

    private fun checkDatabaseAndResume() {
        if (openDatabaseJob?.isActive == true) return
        if (databaseReady) {
            resumeMessages()
            return
        }
        binding.contentView.visibility = View.GONE
        binding.gateView.visibility = View.VISIBLE
        binding.gateMessage.setText(R.string.database_opening)
        binding.gateButton.visibility = View.GONE
        openDatabaseJob = lifecycleScope.launch {
            databaseReady = DatabaseRecovery.ready(this@MainActivity)
            // No look at the lifecycle state here: with the storage already open the answer can come
            // while onResume is still running, when the state is not RESUMED yet, and giving up then
            // left "Opening Messages storage" on the screen for good. onPause cancels this job.
            if (isFinishing || isDestroyed) return@launch
            if (databaseReady) {
                (application as? com.shomer.messages.App)?.startDatabaseWork()
                resumeMessages()
            } else showDatabaseRecovery()
        }
    }

    private fun showDatabaseRecovery() {
        binding.gateView.visibility = View.VISIBLE
        binding.gateMessage.setText(R.string.database_recovery_message)
        binding.gateButton.setText(R.string.database_recovery_options)
        binding.gateButton.visibility = View.VISIBLE
        binding.gateButton.setOnClickListener {
            DsmsAlertBuilder(this)
                .setTitle(R.string.database_recovery_options)
                .setMessage(R.string.database_recovery_instructions)
                .setPositiveButton(R.string.database_try_again) { _, _ -> checkDatabaseAndResume() }
                .setNeutralButton(R.string.database_default_apps) { _, _ ->
                    val action = if (Build.VERSION.SDK_INT >= 24) Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS
                        else Settings.ACTION_SETTINGS
                    runCatching { startActivity(Intent(action)) }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        binding.gateButton.requestFocus()
    }

    private fun resumeMessages() {
        binding.gateMessage.setText(R.string.gate_message)
        binding.gateButton.setText(R.string.gate_button)
        binding.gateButton.visibility = View.VISIBLE
        binding.gateButton.setOnClickListener { requestDefaultSmsRole() }
        com.shomer.messages.util.Reminders.retryOverdue(this)
        val arrivals = getSharedPreferences("arrivals", MODE_PRIVATE)
        val generation = arrivals.getLong("generation", 0L)
        if (generation > arrivals.getLong("list_seen", generation)) {
            scrollTopOnNextLoad = true
            savedInboxViewport.discard()
            followConvoId = null
        }
        arrivals.edit().putLong("list_seen", generation).apply()
        if (followConvoId != null) followUntil = android.os.SystemClock.uptimeMillis() + 4000
        // back on the chat list with no text box in use:
        // no keyboard / "[ English ]" badge left over from New message
        if (currentFocus !is android.widget.EditText) {
            window.decorView.post {
                if (currentFocus !is android.widget.EditText) hideInputMode()
            }
        }
        // failed sends parked as "retry when service returns" also get a
        // chance whenever the user comes back to the app
        com.shomer.messages.util.AutoRetry.sweep(this)
        val isDefault = isDefaultSmsApp()
        // Respect app-open clearing without removing scheduled/import/other app notifications.
        if (isDefault && prefs.notifClearMode == "app") lifecycleScope.launch {
            if (isDefaultSmsApp() && prefs.notifClearMode == "app") {
                runCatching { com.shomer.messages.notify.NotificationHelper.clearMessageAlerts(this@MainActivity) }
            }
        }
        binding.searchRow.visibility = if (prefs.showSearchBar) View.VISIBLE else View.GONE
        applyListLook()
        binding.gateView.visibility = if (isDefault) View.GONE else View.VISIBLE
        binding.contentView.visibility = if (isDefault) View.VISIBLE else View.GONE
        if (isDefault) {
            observeInbox()
            // Settings/permission/color changes own explicit rebinds; ordinary
            // incoming messages should not repaint unchanged rows.
            adapter.rebindAll()
            prefs.wasDefaultSms = true
            askFirstRunPermissions()
            if (!onboardingPermissionsPending) runOnboardingChain()
            loadConversations()
            repo.cleanRecycleBin()
            repo.refreshContactNames()
            dispatchChatRoute()
            if (binding.gateView.visibility == View.GONE && binding.convoList.childCount == 0) {
                // header icons are gone now; the list itself holds focus
                binding.convoList.requestFocus()
            }
        } else {
            binding.gateButton.requestFocus()
        }
    }

    // ============================== default role / permissions ==============================

    private fun isDefaultSmsApp(): Boolean =
        Telephony.Sms.getDefaultSmsPackage(this) == packageName

    private fun requestDefaultSmsRole() {
        val launched = launchSmsRoleRequest(
            modern = {
                if (Build.VERSION.SDK_INT < 29) false
                else {
                    val rm = getSystemService(RoleManager::class.java)
                    if (rm?.isRoleAvailable(RoleManager.ROLE_SMS) != true) false
                    else {
                        startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_SMS), 101)
                        true
                    }
                }
            },
            legacy = {
                val i = Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT)
                i.putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
                startActivityForResult(i, 101)
            }
        )
        if (!launched) {
            DsmsToast.makeText(this, R.string.sms_role_picker_unavailable,
                android.widget.Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val commonPicture = requestCode == ChatBackground.REQ_BG_DOC_ALL ||
            requestCode == ChatBackground.REQ_BG_GALLERY_ALL
        val darkPicture = requestCode == ChatBackground.REQ_BG_DARK
        if (commonPicture || darkPicture || requestCode == ChatBackground.REQ_BG_GALLERY) {
            val target = backgroundPictureTarget(bgTargetConvoId, commonPicture, darkPicture)
            bgTargetConvoId = null
            if (resultCode == RESULT_OK) {
                val uri = data?.data
                if (target != null && uri != null) {
                    lifecycleScope.launch { importBackgroundPicture(uri, target) }
                } else {
                    DsmsToast.makeText(this, R.string.background_picture_not_saved,
                        android.widget.Toast.LENGTH_LONG).show()
                }
            }
            return
        }
        if (requestCode == 101 && resultCode == Activity.RESULT_OK) {
            // onResume will pick it up
        }
    }

    private fun askFirstRunPermissions() {
        if (prefs.permissionsAsked) return
        prefs.permissionsAsked = true
        val wanted = ArrayList<String>()
        for (p in arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_PHONE_STATE)) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) wanted.add(p)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        if (wanted.isNotEmpty()) {
            onboardingPermissionsPending = true
            try {
                requestPermissions(wanted.toTypedArray(), 102)
            } catch (_: IllegalStateException) {
                onboardingPermissionsPending = false
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 102) {
            val wasPending = onboardingPermissionsPending
            onboardingPermissionsPending = false
            repo.refreshContactNames(force = true)
            if (wasPending && !isFinishing && !isDestroyed && isDefaultSmsApp() &&
                lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                runOnboardingChain()
            }
        }
    }

    /** First-run order: battery optimization prompt -> softkey setup (skippable) -> import. */
    private fun runOnboardingChain() {
        if (!prefs.batteryPromptShown) {
            prefs.batteryPromptShown = true
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                DsmsAlertBuilder(this)
                    .setTitle(R.string.battery_title)
                    .setMessage(R.string.battery_message)
                    .setCancelable(false)
                    .setPositiveButton(R.string.allow) { _, _ ->
                        try {
                            startActivity(
                                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                                    .setData(Uri.parse("package:$packageName"))
                            )
                        } catch (_: Exception) { runOnboardingChain() }
                    }
                    .setNegativeButton(R.string.later) { _, _ -> runOnboardingChain() }
                    .show()
                return
            }
        }
        if (!prefs.softkeySetupDone) {
            startActivity(
                Intent(this, com.shomer.messages.ui.settings.SoftkeyConfigActivity::class.java)
                    .putExtra(com.shomer.messages.ui.settings.SoftkeyConfigActivity.EXTRA_ONBOARDING, true)
            )
            return
        }
        maybeImport()
    }

    // ============================== first import ==============================

    /** Imports the phone's texts in the background (notification, no popup)
     *  when the app has none yet. PhoneImport keeps it from looping on an
     *  empty phone store. Settings > Import from phone runs it by hand. */
    private fun maybeImport() {
        com.shomer.messages.util.PhoneImport.autoIfNeeded(this)
    }


    // ============================== list ==============================

    /** perf: refreshes that arrive while one is running (a ping right after
     *  onResume, several pings in a row) are folded into ONE more refresh. */
    private var loadRunning = false
    private var loadAgain = false

    private fun loadConversations() {
        if (!databaseReady || !inboxStarted || !isDefaultSmsApp()) return
        if (loadRunning) { loadAgain = true; return }
        loadRunning = true
        lifecycleScope.launch {
            try { loadConversationsOnce() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Keep current authorized list; next change retries. */ }
            finally {
                loadRunning = false
                if (loadAgain) { loadAgain = false; loadConversations() }
            }
        }
    }

    private suspend fun loadConversationsOnce() {
        run {
            val epoch = inboxEpoch
            val filter = prefs.filterMode
            val sort = prefs.sortMode
            val unreadTop = prefs.unreadOnTop || sort == "unread"
            val notes = prefs.notesEnabled
            val oldItems = adapter.items
            val (allVisible, scheduled) = repo.db.withTransaction {
                com.shomer.messages.data.NotesChat.applyToList(
                    this@MainActivity, repo.db, repo.db.conversations().visible()) to
                    repo.db.messages().convoIdsWithScheduled().toHashSet()
            }
            val (list, diff) = withContext(Dispatchers.Default) {
                val filtered = when (filter) {
                    "unread" -> allVisible.filter { it.unreadCount > 0 }
                    "unknown" -> allVisible.filter { c -> !com.shomer.messages.data.NotesChat.isNotes(c) && c.nameList().all { it.isBlank() } }
                    "groups" -> allVisible.filter { it.isGroup }
                    else -> allVisible
                }
                val base = compareByDescending<ConversationEntity> { it.pinned }
                    .thenByDescending { unreadTop && it.unreadCount > 0 }
                    .thenByDescending { if (unreadTop && it.unreadCount > 0) it.snippetDate else 0L }
                val sorted = when (sort) {
                    "alpha" -> filtered.sortedWith(base.thenBy { it.displayTitle().lowercase() })
                    "oldest" -> filtered.sortedWith(base.thenBy { it.snippetDate })
                    else -> filtered.sortedWith(base.thenByDescending { it.snippetDate })
                }
                sorted to ConversationAdapter.prepareDiff(oldItems, sorted)
            }
            if (!inboxStarted || epoch != inboxEpoch || isFinishing || isDestroyed || !isDefaultSmsApp() ||
                adapter.items !== oldItems) return
            if (filter != prefs.filterMode || sort != prefs.sortMode || notes != prefs.notesEnabled ||
                unreadTop != (prefs.unreadOnTop || prefs.sortMode == "unread")) {
                loadAgain = true
                return
            }
            // Membership proof is compact: a just-hidden/archived/walled row must
            // never be republished from an older prepared diff.
            val liveIds = repo.db.conversations().visibleIds().associateBy { it.id }
            val ordinary = allVisible.filterNot { com.shomer.messages.data.NotesChat.isNotes(it) }
            if (!inboxStarted || epoch != inboxEpoch || isFinishing || isDestroyed || !isDefaultSmsApp()) return
            if (notes != prefs.notesEnabled || ordinary.any { c ->
                    liveIds[c.id]?.let { it.filtered == c.filtered && it.walled == c.walled } != true
                }) {
                loadAgain = true
                return
            }
            updateFilterChip()
            // was the list resting on its top row before this
            // refresh? Then a new message that lands above keeps it on top.
            val lmTop = binding.convoList.layoutManager as? LinearLayoutManager
            val focusedPos = binding.convoList.focusedChild
                ?.let { binding.convoList.getChildAdapterPosition(it) } ?: -1
            val wasAtTop = adapter.items.isEmpty() ||
                ((lmTop?.findFirstVisibleItemPosition() ?: 0) <= 0 && focusedPos <= 0)
            val oldTopId = adapter.items.firstOrNull()?.id
            adapter.applyDiff(list, diff)
            val currentPhotoRevision = ContactPhotoMemory.generation()
            if (photoRevision != currentPhotoRevision) {
                photoRevision = currentPhotoRevision
                if (oldItems.isNotEmpty()) adapter.rebindAll()
            }
            val changedScheduled = (scheduled - scheduledConvoIds) + (scheduledConvoIds - scheduled)
            scheduledConvoIds.clear(); scheduledConvoIds.addAll(scheduled)
            adapter.refreshIds(changedScheduled)
            loadBlockedStatuses(list)
            val topChanged = list.firstOrNull()?.id != oldTopId
            val follow = followConvoId
            val followIdx = if (follow != null &&
                android.os.SystemClock.uptimeMillis() < followUntil)
                list.indexOfFirst { it.id == follow } else -1
            val restored = savedInboxViewport.takeWhenReady(list.isNotEmpty() && !scrollTopOnNextLoad)
            if (restored != null) {
                binding.convoList.layoutManager?.onRestoreInstanceState(restored.layout)
                val pos = list.indexOfFirst { it.id == restored.focusedConversationId }
                if (pos >= 0) scroller?.postFocusPosition(pos)
            } else if (followIdx >= 0 && !scrollTopOnNextLoad) {
                followConvoId = null // returning from a thread gets one restoration, not a repeated focus steal
                val f = currentFocus
                val listHasCursor = f == null || binding.convoList.hasFocus() || f === binding.convoList
                if (followIdx == 0) {
                    // it is (now) the top chat: top of the list, cursor on it
                    binding.convoList.scrollToPosition(0)
                    if (listHasCursor) scroller?.postFocusPosition(0)
                } else if (listHasCursor && binding.convoList.focusedChild?.let {
                        binding.convoList.getChildViewHolder(it).itemId
                    } != follow) {
                    // same place as before: nothing scrolls; only if the
                    // cursor drifted does it go back onto that chat
                    scroller?.postFocusPosition(followIdx)
                }
            } else if (list.isNotEmpty() && (scrollTopOnNextLoad || (wasAtTop && topChanged))) {
                scrollTopOnNextLoad = false
                binding.convoList.scrollToPosition(0)
                // only move the highlight when it is in the list (or
                // nowhere): never pull focus out of the search box/header
                val f = currentFocus
                if (f == null || binding.convoList.hasFocus() || f === binding.convoList) {
                    scroller?.postFocusPosition(0)
                }
            } else if (list.isNotEmpty()) {
                scrollTopOnNextLoad = false
            }
            // header: chat count left, "All read" / "N new" right;
            // the title in the middle never changes or moves
            val totalUnread = allVisible.sumOf { it.unreadCount }
            // perf: labels are only re-set when their text changes (each set
            // re-lays-out the screen)
            setIfChanged(binding.mainTitle, getString(R.string.app_name))
            setIfChanged(binding.chatCount, resources.getQuantityString(
                R.plurals.main_chats, allVisible.size, allVisible.size))
            if (totalUnread > 0) {
                setIfChanged(binding.unreadPill,
                    if (totalUnread > 99) getString(R.string.unread_new_max)
                    else getString(R.string.unread_new, totalUnread))
                binding.unreadPill.visibility = View.VISIBLE
                binding.allRead.visibility = View.GONE
            } else {
                binding.unreadPill.visibility = View.GONE
                binding.allRead.visibility = View.VISIBLE
            }
            binding.emptyLabel.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun setIfChanged(t: android.widget.TextView, s: String) {
        if (t.text?.toString() != s) t.text = s
    }

    private fun openThread(convoId: Long) {
        followConvoId = convoId
        ChatNavigation.open(this, ChatRoute(convoId))
    }

    // ============================== menus ==============================

    private fun setHeaderFocusable(on: Boolean) {
        binding.btnSettings.isFocusable = on
        binding.btnCompose.isFocusable = on
        binding.searchInput.isFocusable = on
        binding.searchInput.isFocusableInTouchMode = on
    }

    private fun headerHasFocus(): Boolean =
        binding.btnSettings.hasFocus() || binding.btnCompose.hasFocus() ||
            binding.searchInput.hasFocus()

    /** Main-screen look; every color derives from the accent and
     *  light/dark, so it follows Settings on the next resume. */
    /** the header's side-width listener is added once, not per resume */
    private var headerFitHooked = false

    private fun applyListLook() {
        ThemeUtils.styleMainHeader(this, binding.headerBar, binding.unreadPill)
        // side texts may use only the room left beside the centered title,
        // so "1234 chats" / "99+ new" can never run into "D-SMS"
        if (!headerFitHooked) binding.headerBar.addOnLayoutChangeListener { v, l, _, r, _, _, _, _, _ ->
            val gap = (6 * resources.displayMetrics.density).toInt()
            val side = (((r - l) - binding.mainTitle.width) / 2 -
                maxOf(v.paddingStart, v.paddingEnd) - gap).coerceAtLeast(0)
            for (t in listOf(binding.chatCount, binding.allRead, binding.unreadPill)) {
                if (t.maxWidth != side) t.maxWidth = side
            }
        }
        headerFitHooked = true
        binding.contentView.setBackgroundColor(ThemeUtils.pageColor(this))
        ThemeUtils.styleSoftkeyBar(binding.softkeyBar)
    }

    private fun enterHeader() {
        setHeaderFocusable(true)
        // the + / menu icons are GONE now, so the only header stop left is
        // the search bar (when it is shown); otherwise this reverts below
        if (!binding.btnCompose.requestFocus() && !binding.btnSettings.requestFocus() &&
            !(binding.searchInput.isShown && binding.searchInput.requestFocus())) {
            // couldn't take focus: revert instead of leaving a half-open header
            setHeaderFocusable(false)
        }
    }

    private fun enterChip() {
        binding.filterChip.isFocusable = true
        if (!binding.filterChip.requestFocus()) binding.filterChip.isFocusable = false
    }

    private fun leaveChip() {
        binding.convoList.requestFocus()
        binding.filterChip.isFocusable = false
    }

    private fun leaveHeader() {
        // ORDER MATTERS: move focus to the list FIRST, and only then lock the
        // header. Disabling the currently-focused view triggers the framework's
        // own emergency focus reassignment, which can fight our hand-off.
        binding.convoList.requestFocus()
        setHeaderFocusable(false)
        if (binding.convoList.hasFocus()) {
            val lm = binding.convoList.layoutManager as? LinearLayoutManager
            val first = lm?.findFirstCompletelyVisibleItemPosition()?.takeIf { it >= 0 }
                ?: lm?.findFirstVisibleItemPosition()?.takeIf { it >= 0 } ?: 0
            scroller?.postFocusPosition(first)
        }
    }

    private fun optionsMenu() {
        val items = arrayOf(
            getString(R.string.menu_search),
            getString(R.string.menu_archived),
            getString(R.string.menu_mark_all_read),
            getString(R.string.reminders),
            getString(R.string.menu_settings)
        )
        DsmsAlertBuilder(this)
            .setCustomTitle(Dialogs.title(this, getString(R.string.softkey_options)))
            .setItems(items) { _, which ->
                when (which) {
                    0 -> startActivity(Intent(this, SearchActivity::class.java))
                    1 -> showArchived()
                    // Sort / Filter removed (list fits, no scrolling)
                    2 -> lifecycleScope.launch {
                        repo.db.conversations().visible().forEach {
                            repo.markIncomingThreadRead(it.id)
                            repo.refreshConversation(it.id)
                        }
                        ChangeBus.ping()
                    }
                    3 -> RemindMe.showList(this, reminderListRequest)
                    4 -> startActivity(Intent(this, com.shomer.messages.ui.settings.SettingsActivity::class.java))
                }
            }
            .show()
    }

    /** Visible banner while a filter is active: shows WHAT is filtered and
     *  clears it on press (user request — the filter was invisible once set). */
    private fun updateFilterChip() {
        val mode = prefs.filterMode
        if (mode == "all" || mode.isBlank()) {
            binding.filterChip.visibility = View.GONE
            return
        }
        val label = when (mode) {
            "unread" -> getString(R.string.filter_unread)
            "unknown" -> getString(R.string.filter_unknown)
            "groups" -> getString(R.string.filter_groups)
            else -> mode
        }
        binding.filterChip.text = getString(R.string.filter_active, label)
        binding.filterChip.visibility = View.VISIBLE
        binding.filterChip.setOnClickListener {
            prefs.filterMode = "all"
            binding.filterChip.isFocusable = false
            binding.convoList.requestFocus()
            loadConversations()
        }
    }

    private fun showArchived() {
        lifecycleScope.launch {
            val archived = com.shomer.messages.data.NotesChat.filterOff(
                this@MainActivity, repo.db.conversations().archivedList())
            if (archived.isEmpty()) {
                DsmsAlertBuilder(this@MainActivity)
                    .setMessage(R.string.no_archived).setPositiveButton(android.R.string.ok, null).show()
                return@launch
            }
            val labels = archived.map { it.displayTitle() }.toTypedArray()
            DsmsAlertBuilder(this@MainActivity)
                .setTitle(R.string.menu_archived)
                .setItems(labels) { _, which ->
                    val convo = archived[which]
                    DsmsAlertBuilder(this@MainActivity)
                        .setCustomTitle(twoLineTitle(convo.displayTitle()))
                        .setItems(arrayOf(
                            getString(R.string.open), getString(R.string.unarchive)
                        )) { _, w ->
                            when (w) {
                                0 -> openThread(convo.id)
                                1 -> lifecycleScope.launch {
                                    repo.db.conversations().setArchived(convo.id, false)
                                    ChangeBus.ping()
                                }
                            }
                        }
                        .show()
                }
                .show()
        }
    }

    /** Mute / notification block / sound & vibration / number block, out of
     *  the main long-press list into one place. */
    /** Mirrors the thread's group-mode picker, incl. the system line rules. */

    /** Same grouping as the thread's options menu. */
    private fun blockAndMenu(c: ConversationEntity) {
        ConvoMenus.notifications(this, repo, c,
            onChanged = { ChangeBus.ping() })
    }

    /** Same grouping as the thread's options menu. */
    private fun customizeMenu(c: ConversationEntity) {
        val items = arrayListOf<Pair<String, () -> Unit>>(
            getString(R.string.chat_background) to {
                bgTargetConvoId = c.id
                com.shomer.messages.ui.ChatBackground.show(this, prefs, c.id, this)
            },
            getString(R.string.pref_message_style) to { pickMessageStyleMain() },
            getString(R.string.pref_message_color) to { messageColorDialogMain(c) }
        )
        DsmsAlertBuilder(this)
            .setTitle(R.string.customize_menu)
            .setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }
            .show()
    }

    private fun pickMessageStyleMain() {
        val values = resources.getStringArray(R.array.style_values)
        val labels = resources.getStringArray(R.array.style_entries)
        val current = values.indexOf(prefs.messageStyle).coerceAtLeast(0)
        DsmsAlertBuilder(this)
            .setTitle(R.string.pref_message_style)
            .setSingleChoiceItems(labels, current) { d, w ->
                d.dismiss()
                androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
                    .edit().putString("message_style", values[w]).apply()
                ChangeBus.ping()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun messageColorDialogMain(c: ConversationEntity) {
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
                    ChangeBus.ping()
                    if (on) chooser()
                }
            }
            column.addView(sw)
        }
        addSwitch(R.string.pref_sent_colored, "sent_colored", true) {
            com.shomer.messages.ui.ChatBackground.chooseColor(
                this, topOptionRes = R.string.sent_color_accent,
                onTop = { prefs.sentColor = ""; ChangeBus.ping() }
            ) { hex -> prefs.sentColor = hex; ChangeBus.ping() }
        }
        addSwitch(R.string.pref_color_incoming, "color_incoming", false) {
            com.shomer.messages.ui.ChatBackground.chooseColor(
                this, topOptionRes = R.string.incoming_color_accent,
                onTop = { prefs.incomingColor = "accent"; ChangeBus.ping() }
            ) { hex -> prefs.incomingColor = hex; ChangeBus.ping() }
        }
        if (c.isGroup) {
            addSwitch(R.string.pref_group_colors, "group_member_colors", false) {}
        }
        DsmsAlertBuilder(this)
            .setTitle(R.string.pref_message_color)
            .setView(android.widget.ScrollView(this).apply { addView(column) })
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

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
                    ChangeBus.ping()
                }
                com.shomer.messages.ui.DsmsToast.makeText(this,
                    if (name.isBlank()) R.string.group_name_removed else R.string.group_name_set,
                    android.widget.Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Options-dialog header capped at two lines — a large group's member list
     *  no longer swallows the screen. */
    private fun twoLineTitle(text: String): android.widget.TextView {
        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }
        return android.widget.TextView(this).apply {
            this.text = text
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(22), dp(18), dp(22), dp(6))
        }
    }

    private fun convoOptions(c: ConversationEntity) {
        lifecycleScope.launch { convoOptionsInner(c) }
    }

    private suspend fun convoOptionsInner(c: ConversationEntity) {
        val hasMedia = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try { repo.db.messages().mediaCountForConvo(c.id) > 0 } catch (_: Exception) { true }
        }
        val items = ArrayList<Pair<String, () -> Unit>>()
        val isNotes = com.shomer.messages.data.NotesChat.isNotes(c)
        if (!c.isGroup && !isNotes) {
            // View the contact, or add the number when it isn't saved yet
            val number = c.addressList().firstOrNull().orEmpty()
            val lookupUri = ContactsHelper.lookupContactUri(this, number)
            if (lookupUri != null) {
                items += getString(R.string.view_contact) to {
                    try { startActivity(Intent(Intent.ACTION_VIEW, lookupUri)) } catch (_: Exception) {}
                }
            } else if (number.isNotBlank()) {
                items += getString(R.string.add_to_contacts) to {
                    // some contacts apps show only the pick-existing list for
                    // INSERT_OR_EDIT, with no create-new row; offer the choice
                    // ourselves so both paths always exist
                    val labels = arrayOf(
                        getString(R.string.contact_create_new),
                        getString(R.string.contact_add_existing)
                    )
                    DsmsAlertBuilder(this)
                        .setTitle(number)
                        .setItems(labels) { _, which ->
                            try {
                                // an email thread's address belongs in the
                                // contact's EMAIL field, not the number field
                                val field = if (number.contains("@"))
                                    android.provider.ContactsContract.Intents.Insert.EMAIL
                                else android.provider.ContactsContract.Intents.Insert.PHONE
                                if (which == 0) {
                                    startActivity(Intent(Intent.ACTION_INSERT).apply {
                                        type = android.provider.ContactsContract.Contacts.CONTENT_TYPE
                                        putExtra(field, number)
                                    })
                                } else {
                                    startActivity(Intent(Intent.ACTION_INSERT_OR_EDIT).apply {
                                        type = android.provider.ContactsContract.Contacts.CONTENT_ITEM_TYPE
                                        putExtra(field, number)
                                    })
                                }
                            } catch (_: Exception) {}
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
        }
        if (c.isGroup) {
            items += getString(
                if (c.customName.isBlank()) R.string.name_group else R.string.rename_group
            ) to { nameGroupDialog(c) }
        }
        items += (if (c.pinned) getString(R.string.unpin) else getString(R.string.pin)) to {
            lifecycleScope.launch { repo.db.conversations().setPinned(c.id, !c.pinned); ChangeBus.ping() }
        }
        items += (if (c.archived) getString(R.string.unarchive) else getString(R.string.archive)) to {
            lifecycleScope.launch {
                repo.db.conversations().setArchived(c.id, !c.archived); ChangeBus.ping()
            }
        }
        if (!isNotes && !c.hidden) items += ConvoMenus.hideEntry(this, repo, c)
        if (!isNotes) items += getString(R.string.block_and_menu) to { blockAndMenu(c) }
        if (c.isGroup) {
            items += getString(R.string.participants_title, c.addressList().size) to {
                GroupParticipants.show(this, c)
            }
        }
        if (hasMedia) items += getString(R.string.view_media) to {
            startActivity(Intent(this, MediaViewerActivity::class.java)
                .putExtra(MediaViewerActivity.EXTRA_CONVO_ID, c.id))
        }
        if (!isNotes) items += getString(R.string.schedule_send) to { scheduleForConvo(c) }
        items += getString(R.string.remind_me) to {
            RemindMe.pick(this, c.id, -1L)
        }
        items += getString(R.string.select_conversations) to { enterConvoSelection(c.id) }
        val hasUnread = c.unreadCount > 0
        // notes never count as unread (no badge), so no Mark unread there
        if (!isNotes) items += (if (hasUnread) getString(R.string.mark_read) else getString(R.string.mark_unread)) to {
            lifecycleScope.launch {
                if (hasUnread) repo.markIncomingThreadRead(c.id)
                else repo.markNewestLocallyUnread(c.id)
                repo.refreshConversation(c.id)
                ChangeBus.ping()
            }
        }
        items += getString(R.string.delete_thread) to { deleteThreadFlow(c) }

        DsmsAlertBuilder(this)
            .setCustomTitle(twoLineTitle(c.displayTitle()))
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .show()
    }

    private var focusHookInstalled = false

    private fun setupDefaultSoftkeys() {
        if (!focusHookInstalled) {
            focusHookInstalled = true
            // "Open" means the focused conversation — with focus on the top-bar
            // buttons there is nothing to open, so the label follows the focus
            binding.root.viewTreeObserver.addOnGlobalFocusChangeListener { _, _ ->
                if (!selectingConvos) setupDefaultSoftkeys()
            }
        }
        softkeys?.set(
            getString(R.string.softkey_options),
            if (binding.convoList.hasFocus()) getString(R.string.softkey_open) else null,
            getString(R.string.softkey_new_message),
            onLeft = { optionsMenu() },
            onCenter = { (binding.convoList.focusedChild)?.performClick() },
            onRight = { scrollTopOnNextLoad = true; followConvoId = null; startActivity(Intent(this, ComposeActivity::class.java)) },
            onMenu = { optionsMenu() }
        )
    }

    private fun scheduleForConvo(c: ConversationEntity) {
        inboxSchedule.open(c.id)
        showInboxScheduleDraft()
    }

    private fun showInboxScheduleDraft() {
        if (inboxScheduleDialog?.isShowing == true || inboxSchedulePicking || isFinishing || isDestroyed ||
            inboxSchedule.state.value?.stage != InboxScheduleDraft.Stage.EDITING) return
        val input = android.widget.EditText(this).apply {
            hint = getString(R.string.compose_hint)
            setSingleLine(false)
            maxLines = 5
            setText(inboxSchedule.text)
            setSelection(length())
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    inboxSchedule.saveText(s?.toString().orEmpty())
                }
                override fun afterTextChanged(s: android.text.Editable?) = Unit
            })
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val wrap = android.widget.FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0); addView(input)
        }
        val dialog = DsmsAlertBuilder(this)
            .setTitle(R.string.schedule_send)
            .setView(wrap)
            .setPositiveButton(R.string.next, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> inboxSchedule.close() }
            .setOnCancelListener { inboxSchedule.close() }
            .show()
        inboxScheduleDialog = dialog
        dialog.setOnDismissListener { if (inboxScheduleDialog === dialog) inboxScheduleDialog = null }
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            if (inboxSchedule.text.isBlank()) {
                DsmsToast.makeText(this, R.string.schedule_needs_text, android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            inboxSchedulePicking = true
            dialog.dismiss()
            ScheduleTimePicker.show(this, onCancelled = {
                inboxSchedulePicking = false
                window.decorView.post { showInboxScheduleDraft() }
            }) { at ->
                inboxSchedulePicking = false
                val repository = repo
                inboxSchedule.submit { convoId, body -> repository.scheduleMessage(convoId, body, at) != null }
            }
        }
    }

    private val scheduledConvoIds = HashSet<Long>()

    private fun loadBlockedStatuses(list: List<ConversationEntity>) {
        blockedWaiting = list
        if (blockedJob?.isActive == true) return
        blockedJob = lifecycleScope.launch {
            try {
                while (inboxStarted) {
                    val next = blockedWaiting ?: break
                    blockedWaiting = null
                    val answers = ConversationAdapter.blockedSnapshot(this@MainActivity, next)
                    if (inboxStarted && isDefaultSmsApp() && adapter.items === next) adapter.applyBlockedSnapshot(answers)
                }
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { /* Status presentation only; action checks stay fresh. */ }
            finally { blockedJob = null }
        }
    }

    // ---------------- chat background (from long-press) ----------------
    private var bgTargetConvoId: Long? = null

    override fun applyBackgroundForCurrent() {
        // the main list has no backdrop of its own; nothing to repaint here.
        // The chosen background shows when the thread opens.
    }

    override fun startPicturePickerForBackground(convoId: Long) {
        bgTargetConvoId = convoId
        try {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "image/*"
            }
            startActivityForResult(i, if (convoId == ChatBackground.ALL_THREADS)
                ChatBackground.REQ_BG_DOC_ALL else ChatBackground.REQ_BG_GALLERY)
        } catch (_: Exception) {
            com.shomer.messages.ui.DsmsToast.makeText(this, R.string.no_file_picker,
                android.widget.Toast.LENGTH_LONG).show()
        }
    }

    // ---------------- conversation multi-select ----------------
    private var selectingConvos = false
    private val selectedConvoIds = HashSet<Long>()

    private fun enterConvoSelection(initialId: Long) {
        selectingConvos = true
        selectedConvoIds.clear()
        selectedConvoIds.add(initialId)
        adapter.rebindAll()
        updateSelectionSoftkeys()
        val showBar = softkeys?.shouldShow() != true
        binding.mainSelectionBar.visibility = if (showBar) View.VISIBLE else View.GONE
        binding.searchRow.visibility = View.GONE
        binding.btnSelCancelMain.setOnClickListener { exitConvoSelection() }
        binding.btnSelDeleteMain.setOnClickListener { deleteSelectedConvos() }
    }

    private fun exitConvoSelection() {
        selectingConvos = false
        selectedConvoIds.clear()
        adapter.rebindAll()
        setupDefaultSoftkeys()
        binding.mainSelectionBar.visibility = View.GONE
        binding.searchRow.visibility = if (prefs.showSearchBar) View.VISIBLE else View.GONE
    }

    private fun toggleConvoSelection(id: Long) {
        if (id in selectedConvoIds) selectedConvoIds.remove(id) else selectedConvoIds.add(id)
        adapter.refreshIds(listOf(id))
        updateSelectionSoftkeys()
        binding.btnSelDeleteMain.text = getString(R.string.delete_n, selectedConvoIds.size)
    }

    /** Long-press while selecting (touch users): the actions as a dialog. */
    private fun convoSelectionActions() {
        DsmsAlertBuilder(this)
            .setItems(arrayOf(
                getString(R.string.delete_n, selectedConvoIds.size),
                getString(R.string.cancel_selection)
            )) { _, which ->
                when (which) {
                    0 -> deleteSelectedConvos()
                    1 -> exitConvoSelection()
                }
            }
            .show()
    }

    private fun focusedConvo(): ConversationEntity? {
        val v = binding.convoList.focusedChild ?: return null
        val pos = binding.convoList.getChildAdapterPosition(v)
        return adapter.items.getOrNull(pos)
    }

    private fun updateSelectionSoftkeys() {
        softkeys?.set(
            getString(android.R.string.cancel), getString(R.string.select),
            getString(R.string.delete_n, selectedConvoIds.size),
            onLeft = { exitConvoSelection() },
            onCenter = { focusedConvo()?.let { toggleConvoSelection(it.id) } },
            onRight = { deleteSelectedConvos() },
            onMenu = { exitConvoSelection() }
        )
    }

    private fun deleteSelectedConvos() {
        if (selectedConvoIds.isEmpty()) return
        val ids = selectedConvoIds.toList()
        DsmsAlertBuilder(this).destructive()
            .setTitle(getString(R.string.delete_n, ids.size))
            .setMessage(R.string.delete_convos_confirm)
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    for (id in ids) repo.deleteThread(id, includeLocked = true)
                    exitConvoSelection()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun deleteThreadFlow(c: ConversationEntity) {
        lifecycleScope.launch {
            val locked = repo.db.messages().lockedCount(c.id)
            if (locked > 0) {
                DsmsAlertBuilder(this@MainActivity).destructive()
                    .setTitle(R.string.delete_thread)
                    .setMessage(getString(R.string.delete_thread_locked, locked))
                    .setPositiveButton(R.string.delete_all) { _, _ ->
                        lifecycleScope.launch { repo.deleteThread(c.id, includeLocked = true) }
                    }
                    .setNeutralButton(R.string.keep_locked) { _, _ ->
                        lifecycleScope.launch { repo.deleteThread(c.id, includeLocked = false) }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            } else {
                DsmsAlertBuilder(this@MainActivity).destructive()
                    .setMessage(getString(R.string.delete_thread_confirm, c.displayTitle()))
                    .setPositiveButton(R.string.delete) { _, _ ->
                        lifecycleScope.launch { repo.deleteThread(c.id, includeLocked = true) }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    // ============================== keys ==============================

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!databaseReady) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && (event.keyCode == KeyEvent.KEYCODE_BACK ||
                event.keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT)) {
            savedInboxViewport.discard()
            followConvoId = null
            scrollTopOnNextLoad = false
            scroller?.cancelPendingFocus()
        }
        if (softkeys?.handleKey(event) == true) return true
        // the filter banner sits between the list and the header in the focus
        // chain: list-at-top + UP lands here first, UP again reaches the
        // header, DOWN (or BACK) returns to the list, CENTER clears the filter
        if (binding.filterChip.hasFocus()) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        // header icons are gone: only move up when the search
                        // bar can take focus; otherwise stay on the banner
                        enterHeader()
                        if (headerHasFocus()) binding.filterChip.isFocusable = false
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_BACK -> {
                        leaveChip()
                        return true
                    }
                }
            }
            return super.dispatchKeyEvent(event) // CENTER -> click (clears filter)
        }
        if (headerHasFocus()) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        // buttons -> search bar (only if it's actually on screen AND
                        // takes focus) -> otherwise straight to the list. isShown checks
                        // parent visibility too; requestFocus() result is the final word,
                        // so this can never get stuck.
                        if (!binding.searchInput.hasFocus() && binding.searchInput.isShown &&
                            binding.searchInput.requestFocus()
                        ) return true
                        leaveHeader()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        // nothing above the search bar any more (header icons are gone)
                        return true
                    }
                    KeyEvent.KEYCODE_BACK -> {
                        // escape hatch: Back always drops from the header to the list
                        leaveHeader()
                        return true
                    }
                }
            }
        }
        else if (binding.filterChip.isFocusable && !binding.filterChip.hasFocus()) {
            binding.filterChip.isFocusable = false
        }
        else if (binding.btnSettings.isFocusable) {
            // focus left the header by other means (touch, dialogs): relock it,
            // so a list refresh can never park focus up there
            setHeaderFocusable(false)
        }
        if (selectingConvos && event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_BACK
        ) {
            exitConvoSelection()
            return true
        }
        if (selectingConvos && event.action == KeyEvent.ACTION_DOWN &&
            (binding.btnSelCancelMain.hasFocus() || binding.btnSelDeleteMain.hasFocus())
        ) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    binding.convoList.requestFocus()
                    val lm = binding.convoList.layoutManager as? LinearLayoutManager
                    lm?.findFirstVisibleItemPosition()?.takeIf { it >= 0 }
                        ?.let { scroller?.focusPosition(it) }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    enterHeader()
                    return true
                }
            }
        }
        if (binding.contentView.visibility == View.VISIBLE && scroller?.onKey(event) == true) return true
        // the green key is taken in BaseActivity: in the inbox it does nothing
        return super.dispatchKeyEvent(event)
    }
}
