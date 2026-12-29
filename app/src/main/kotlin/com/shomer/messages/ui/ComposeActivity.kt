package com.shomer.messages.ui

import android.app.Activity

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.shomer.messages.R
import com.shomer.messages.dpad.Dpad
import com.shomer.messages.data.GroupMode
import com.shomer.messages.data.Repo
import com.shomer.messages.databinding.ActivityComposeBinding
import com.shomer.messages.databinding.ItemSuggestionBinding
import com.shomer.messages.util.ContactsHelper
import com.shomer.messages.util.Prefs
import com.shomer.messages.util.PhoneUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ADMISSION_SESSION = "compose.admission_session"
private const val ADMISSION_TOKEN = "compose.admission_token"
private const val ADMISSION_HELD = "compose.admission_held"
private const val REGULAR_DRAFT_BASELINE = "compose.regular_draft_baseline"
private const val ADMISSION_TRANSFERRED = "compose.admission_transferred"
private const val ADMISSION_DETACHED = "compose.admission_detached"
private const val LEGACY_EXTERNAL_FENCE = "compose.legacy_external_fence"
private const val LEGACY_EXTERNAL_PARTS_OK = "compose.legacy_external_parts_ok"
private val liveRegularEditors = ComposeRegularEditors()
private val livePrivateEditors = ComposePrivateEditors()

class ComposeActivity : BaseActivity() {
    companion object {
        private val liveScreens = java.util.Collections.newSetFromMap(java.util.WeakHashMap<ComposeActivity, Boolean>())

        /** A shared, forwarded or half-sent message is open and exists only in its own screen. */
        fun holdsUnsavedShare(): Boolean = liveScreens.any { it.holdsOwnContent() }

        /** Only editors in the inbox task can be removed by Main's clear-top
         * route. Independent external tasks stay alive with their own grants
         * and draft checkpoints; never discard a held recovery screen. */
        internal fun prepareTaskForChatNavigation(taskId: Int?, caller: Activity): Boolean =
            liveScreens.toList().filter { it !== caller && !it.isFinishing && !it.isDestroyed &&
                (if (taskId == null) !it.privateStandaloneEditor else it.taskId == taskId)
            }.all { it.prepareForChatNavigation() }
    }

    private val externalEntry get() = intent.getBooleanExtra(EXTRA_PUBLIC_ENTRY, false)
    private var transferredAdmissionDraft = false
    private var detachedRegularDraft = false
    private var regularEditorLease: Long? = null
    private var regularEditorBaseline: Prefs.StoredDraft? = null
    private var legacyExternalRecovery = false
    private var legacyExternalFence = false
    private var legacyPartsComplete = true
    private val privateStandaloneEditor get() =
        (externalEntry || detachedRegularDraft) && !transferredAdmissionDraft
    private val privateExternalShare get() = privateStandaloneEditor && externalEntry && isShareIntent()
    private var externalCheckpoint: String? = null
    private val privateEditorInstance = Any()
    private var privateEditorLease: String? = null
    private var refusedPrivateEditor = false

    private fun claimPrivateEditor(session: String): Boolean {
        if (!livePrivateEditors.claim(session, privateEditorInstance)) return false
        val previous = privateEditorLease
        privateEditorLease = session
        if (previous != null && previous != session) livePrivateEditors.release(previous, privateEditorInstance)
        return true
    }

    private fun releasePrivateEditor() {
        privateEditorLease?.let { livePrivateEditors.release(it, privateEditorInstance) }
        privateEditorLease = null
    }

    private fun ownsPrivateEditor(owner: ComposeAdmissionJournal.Owner): Boolean =
        owner.kind != ComposeAdmissionJournal.Kind.EXTERNAL ||
            privateEditorLease == owner.checkpoint && livePrivateEditors.owns(owner.checkpoint, privateEditorInstance)
    private var needsShareTarget = false
    private var admissionSession = ForwardHandoff.newToken()
    private var admissionToken: String? = null
    private var admissionOwner: ComposeAdmissionJournal.Owner? = null
    private val admissionJournal by lazy { PrivateComposeAdmissionStore.journal(applicationContext) }
    private val admissionEditors by lazy { ComposeAdmissionEditor(applicationContext, admissionJournal) }
    private var admissionHeld = false
    private var admissionDestination: Long? = null
    private var originalEditorLoaded = false
    private var admissionObserver: kotlinx.coroutines.Job? = null

    private lateinit var binding: ActivityComposeBinding
    private lateinit var repo: Repo
    private var contacts: List<ContactsHelper.Contact> = emptyList()
    private data class ContactSearchRow(val contact: ContactsHelper.Contact, val name: String, val t9: String,
        val digits: String, val identity: String, val names: List<String>, val t9Names: List<String>)
    private var contactIndex = emptyList<ContactSearchRow>()
    private var contactNamesByIdentity = emptyMap<String, String>()
    private var suggestionSearch: kotlinx.coroutines.Job? = null
    private var queryGeneration = 0L
    private val suggestionEntry = RecipientSuggestionEntry()

    private data class RecipientPress(val key: Int, val device: Int, val time: Long, val text: String, val picking: Boolean)
    private var recipientPress: RecipientPress? = null
    private val recipients = ArrayList<String>()
    private var groupMode = GroupMode.BROADCAST
    private val pendingAttachments = ArrayList<Triple<String, String, String>>()
    private var submitting = false
    private var choosingNumber = false
    private var usesNewDraft = false
    private var newDraftGeneration: Long? = null
    private var forwardToken: String? = null
    private var forwardOwner: String? = null
    private var discardForward = false
    private val supportedExternalActions = setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE, Intent.ACTION_SENDTO, Intent.ACTION_VIEW)
    private val newDraftState by lazy { getSharedPreferences("new_message_draft", MODE_PRIVATE) }
    private var clearText: ClearText? = null
    /** HOLD OK/center in the message box: record a voice note; release attaches it. */
    private val holdToRecord = HoldToRecord(
        this,
        fieldProvider = { binding.bodyInput.takeIf { it.hasFocus() && !submitting } },
        maxBytes = { VoiceRecordingBudget.available(this, pendingAttachments, binding.bodyInput.text.toString()) },
        onDone = { path, mime, name ->
            if (com.shomer.messages.util.AttachLimits.fits(this, pendingAttachments, mime, java.io.File(path).length())) {
                pendingAttachments.add(Triple(path, mime, name)); updateAttachChip()
            } else {
                java.io.File(path).delete()
                toastShort(R.string.attachment_too_large)
            }
        }
    )
    private lateinit var suggestionAdapter: SuggestionAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        liveScreens.add(this)
        transferredAdmissionDraft = savedInstanceState?.getBoolean(ADMISSION_TRANSFERRED) == true
        cameraCapture.restore(savedInstanceState)
        if (!com.shomer.messages.util.UserStorage.isUnlocked(this) ||
            (externalEntry && intent.action !in supportedExternalActions)) {
            finish()
            return
        }
        repo = Repo.get(this)
        // Dialer "send message" hand-off: a single-recipient sms:/smsto: with no
        // body should go straight to that conversation. Decide this BEFORE
        // inflating the compose layout — inflating first showed the new-message
        // screen for a split second before the thread opened.
        if (routeDialerHandoffEarly()) return
        admissionSession = savedInstanceState?.getString(ADMISSION_SESSION) ?: admissionSession
        detachedRegularDraft = savedInstanceState?.getBoolean(ADMISSION_DETACHED) == true
        val candidateRegular = !externalEntry && intent.action == null &&
            intent.getStringExtra(ForwardHandoff.EXTRA_TOKEN) == null
        var convertedSavedSibling = false
        if ((candidateRegular || transferredAdmissionDraft) && !detachedRegularDraft &&
            savedInstanceState?.getString(ADMISSION_TOKEN) == null &&
            savedInstanceState?.getBoolean(ADMISSION_HELD) != true) {
            val baseline = prefs.storedDraft(NEW_DRAFT_ID)
            val generation = savedInstanceState?.takeIf { it.containsKey("new_draft_generation") }
                ?.getLong("new_draft_generation") ?: baseline.generation
            val savedBaseline = savedInstanceState?.getString(REGULAR_DRAFT_BASELINE)
            val verified = savedInstanceState == null ||
                generation == baseline.generation && savedBaseline == baseline.baselineHash()
            if (verified && liveRegularEditors.attach(generation, admissionSession)) {
                regularEditorLease = generation
                regularEditorBaseline = baseline
            } else if (!transferredAdmissionDraft) {
                detachedRegularDraft = true
                convertedSavedSibling = savedInstanceState != null
            }
        }
        legacyExternalRecovery = convertedSavedSibling || (privateStandaloneEditor && externalEntry &&
            !isShareIntent() && savedInstanceState != null && !savedInstanceState.containsKey(ADMISSION_SESSION))
        legacyExternalFence = legacyExternalRecovery || savedInstanceState?.getBoolean(LEGACY_EXTERNAL_FENCE) == true
        legacyPartsComplete = savedInstanceState?.getBoolean(LEGACY_EXTERNAL_PARTS_OK, true) ?: true
        binding = ActivityComposeBinding.inflate(layoutInflater)
        if (privateStandaloneEditor && !legacyExternalRecovery) {
            for (input in listOf(binding.bodyInput, binding.recipientInput)) {
                input.isSaveEnabled = false
                input.isSaveFromParentEnabled = false
            }
            binding.bodyInput.filters = binding.bodyInput.filters +
                android.text.InputFilter.LengthFilter(ForwardHandoff.MAX_TEXT)
            binding.recipientInput.filters = binding.recipientInput.filters +
                android.text.InputFilter.LengthFilter(2048)
        }
        setContentView(binding.root)
        groupMode = if (prefs.defaultGroupMode == "group_mms") GroupMode.GROUP_MMS else GroupMode.BROADCAST

        suggestionAdapter = SuggestionAdapter { pick(it) }
        binding.suggestionList.layoutManager = SteadyLinearLayoutManager(this)
        binding.suggestionList.adapter = suggestionAdapter

        binding.btnBack.setOnClickListener { goBack() }
        binding.composeAdmissionInspect.setOnClickListener { inspectAdmissionChat() }
        binding.btnGroupMode.setOnClickListener { pickGroupMode() }
        binding.btnStart.setOnClickListener { start() }
        binding.btnSchedule.setOnClickListener { startScheduled() }
        binding.btnComposeAttach.setOnClickListener {
            AttachOrPaste.open(this, binding.bodyInput,
                onAttach = { pickAttachment() },
                onRecord = { recordAudioAttachment() },
                clear = clearText?.entry().orEmpty())
        }
        binding.attachChip.setOnClickListener { manageAttachments() }

        // notice the system's own paste into both boxes
        com.shomer.messages.util.ClipboardGuard.watch(binding.recipientInput)
        com.shomer.messages.util.ClipboardGuard.watch(binding.bodyInput)
        binding.recipientInput.addTextChangedListener(object : TextWatcher {

            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { filterSuggestions(s?.toString().orEmpty()) }
        })
        binding.recipientInput.setOnEditorActionListener { _, _, event ->
            if (event == null && binding.recipientInput.hasFocus() && hasWindowFocus()) {
                confirmRecipientInput()
                true
            } else false
        }
        binding.recipientInput.setOnFocusChangeListener { _, focused ->
            if (!focused) {
                recipientPress = null
                suggestionEntry.clear()
            }
        }
        binding.bodyInput.setOnFocusChangeListener { _, focused -> if (!focused) holdToRecord.cancel() }
        // hold-to-record sees OK first; a short OK goes on to the keyboard
        binding.bodyInput.preImeKeyHandler = { e ->
            !admissionHeld && holdToRecord.claimPreIme(e) && (dispatchKeyEvent(e) || true)
        }

        clearText = ClearText(this, binding.bodyInput) { !submitting }
        softkeys = Softkeys(this, binding.softkeyBar).also { updateComposeSoftkeys(it) }
        if (softkeys?.shouldShow() == true) {
            // softkeys carry Attach + Send — hide only those; the schedule
            // button has no softkey slot, so it stays visible for everyone
            binding.btnComposeAttach.visibility = View.GONE
            binding.btnStart.visibility = View.GONE
        }

        ThemeUtils.applyFocusHighlightRound(
            binding.btnBack, binding.btnComposeAttach, binding.btnSchedule
        )
        binding.recipientChips.isFocusable = true
        binding.recipientChips.isFocusableInTouchMode = false
        ThemeUtils.applyButtonFocus(binding.btnStart)
        ThemeUtils.applyFocusHighlight(
            binding.recipientInput, binding.recipientChips,
            binding.btnGroupMode, binding.attachChip
        )
        // compose body: NO focus ring at all (it never tracked the text
        // reliably). The shaded box background is the field's own visual and
        // grows with the text; the blinking cursor marks focus.

        lifecycleScope.launch {
            val (loaded, indexed) = withContext(Dispatchers.IO) {
                val found = ContactsHelper.loadAll(this@ComposeActivity)
                found to found.map { contact ->
                    val name = contact.name.lowercase()
                    val t9 = t9Of(contact.name)
                    ContactSearchRow(contact, name, t9, contact.number.filter(Char::isDigit),
                        PhoneUtils.normalize(contact.number), name.split(wordSplit), t9.split(wordSplit))
                }.sortedBy { it.name }
            }
            contacts = loaded
            contactIndex = indexed
            contactNamesByIdentity = indexed.associate { it.identity to it.contact.name }
            updateRecipientLabel()
            if (pickMode || !binding.recipientInput.text.isNullOrBlank()) {
                filterSuggestions(binding.recipientInput.text?.toString().orEmpty())
            }
        }

        admissionSession = savedInstanceState?.getString(ADMISSION_SESSION) ?: admissionSession
        admissionToken = savedInstanceState?.getString(ADMISSION_TOKEN)
        forwardToken = if (!detachedRegularDraft && !transferredAdmissionDraft &&
            !externalEntry && intent.action == null) intent.getStringExtra(ForwardHandoff.EXTRA_TOKEN) else null
        val savedForwardOwner = savedInstanceState?.getString("forward_owner")
        val normalDraft = !privateStandaloneEditor && (savedInstanceState?.getBoolean("uses_new_draft")
            ?: (!externalEntry && intent.action == null && forwardToken == null))
        val draftGeneration = savedInstanceState?.takeIf { it.containsKey("new_draft_generation") }
            ?.getLong("new_draft_generation") ?: prefs.storedDraft(NEW_DRAFT_ID).generation
        admissionOwner = when {
            forwardToken != null && savedForwardOwner != null ->
                ComposeAdmissionJournal.Owner(ComposeAdmissionJournal.Kind.FORWARD,
                    checkpoint = requireNotNull(forwardToken), forwardOwner = savedForwardOwner)
            normalDraft && forwardToken == null ->
                ComposeAdmissionJournal.Owner(ComposeAdmissionJournal.Kind.DRAFT, generation = draftGeneration)
            forwardToken == null -> ComposeAdmissionJournal.Owner(ComposeAdmissionJournal.Kind.EXTERNAL, checkpoint = admissionSession)
            else -> null // a brand-new forward claims its original token first
        }
        val privateOwner = admissionOwner?.takeIf { it.kind == ComposeAdmissionJournal.Kind.EXTERNAL }
        if (privateOwner != null && !claimPrivateEditor(privateOwner.checkpoint)) {
            // Never consume or display the editable payload in a competing Activity.
            refusedPrivateEditor = true
            admissionHeld = true
            for (input in listOf(binding.bodyInput, binding.recipientInput)) {
                input.isSaveEnabled = false
                input.isSaveFromParentEnabled = false
            }
            toastShort(R.string.share_checkpoint_unavailable)
            finish()
            return
        }
        val recovering = if (savedInstanceState != null && normalDraft &&
            draftGeneration < prefs.storedDraft(NEW_DRAFT_ID).generation && admissionToken == null)
            ComposeAdmissionJournal.Lookup.StaleCheckpoint
        else admissionOwner?.let { owner -> admissionJournal.lookup(owner, admissionToken) }
        if (savedInstanceState?.getBoolean(ADMISSION_HELD) == true ||
            transferredAdmissionDraft && regularEditorLease == null ||
            recovering != null && recovering != ComposeAdmissionJournal.Lookup.Editable) {
            usesNewDraft = normalDraft && forwardToken == null
            if (usesNewDraft) newDraftGeneration = draftGeneration
            restoreAdmission(recovering ?: ComposeAdmissionJournal.Lookup.Unavailable)
            return
        }

        if (transferredAdmissionDraft) {
            val draft = prefs.storedDraft(NEW_DRAFT_ID)
            usesNewDraft = true
            newDraftGeneration = draft.generation
            for (input in listOf(binding.bodyInput, binding.recipientInput)) {
                input.isSaveEnabled = false
                input.isSaveFromParentEnabled = false
            }
            binding.bodyInput.setText(draft.text)
            binding.bodyInput.setSelection(draft.start, draft.end)
            binding.recipientInput.setText(draft.recipientQuery)
            draft.recipients.orEmpty().split('|').filterTo(recipients, ::isValidRecipient)
            pendingAttachments.addAll(DraftPrompt.decode(draft.attachments))
            groupMode = draft.groupMode ?: groupMode
        } else if (forwardToken != null) {
            // TextView's automatic saved state includes its complete editable text.
            // The forward snapshot belongs in app-private storage, not a Bundle.
            binding.bodyInput.isSaveEnabled = false
            binding.bodyInput.isSaveFromParentEnabled = false
            binding.recipientInput.isSaveEnabled = false
            binding.recipientInput.isSaveFromParentEnabled = false
            binding.bodyInput.filters = binding.bodyInput.filters + android.text.InputFilter.LengthFilter(ForwardHandoff.MAX_TEXT)
            binding.recipientInput.filters = binding.recipientInput.filters + android.text.InputFilter.LengthFilter(2048)
            val opened = runCatching {
                ForwardHandoff.open(this, requireNotNull(forwardToken), savedInstanceState?.getString("forward_owner"))
            }.getOrNull()
            if (opened == null) {
                draftDone = true
                toastShort(R.string.forward_handoff_unavailable)
                finish()
                return
            }
            forwardOwner = opened.first
            admissionOwner = ComposeAdmissionJournal.Owner(ComposeAdmissionJournal.Kind.FORWARD,
                checkpoint = requireNotNull(forwardToken), forwardOwner = opened.first)
            val state = opened.second
            if (state.attachments.any { ComposeAttachments.ownedPart(this, it.first)?.length()?.let { n -> n > 0 } != true }) {
                draftDone = true
                toastShort(R.string.forward_missing_attachment)
                finish()
                return
            }
            binding.bodyInput.setText(state.text)
            binding.bodyInput.setSelection(state.start.coerceIn(0, state.text.length),
                state.end.coerceIn(0, state.text.length))
            pendingAttachments.addAll(state.attachments)
            state.recipients.filterTo(recipients, ::isValidRecipient)
            binding.recipientInput.setText(state.query)
            binding.recipientInput.setSelection(state.query.length)
            if (state.mode == GroupMode.GROUP_MMS || state.mode == GroupMode.BROADCAST) groupMode = state.mode
        } else if (privateStandaloneEditor) {
            if (savedInstanceState == null) {
                if (!detachedRegularDraft) handleIncomingIntent()
                needsShareTarget = privateExternalShare && recipients.isEmpty()
            } else if (legacyExternalRecovery) {
                // Pre-journal generic external instances used framework view state.
                // Read it once, but never accept a send from that uncertain restoration.
                savedInstanceState.getStringArrayList("recipients")?.filterTo(recipients, ::isValidRecipient)
                val original = runCatching {
                    DraftPrompt.references(savedInstanceState.getString("attachments").orEmpty())
                }.getOrNull()
                legacyPartsComplete = original != null && original.all {
                    ComposeAttachments.ownedPart(this, it.first)?.length()?.let { n -> n > 0 } == true
                }
                pendingAttachments.addAll(original.orEmpty())
                groupMode = savedInstanceState.getInt("group_mode", groupMode)
                holdAdmission(R.string.compose_admission_legacy_review)
            } else {
                val restored = savedInstanceState.getString(ExternalShareSnapshot.BUNDLE_KEY)?.let {
                    runCatching {
                        if (it == admissionSession) ExternalShareSnapshot.readOwned(this, it)
                        else ExternalShareSnapshot.claim(this, it)
                    }.getOrNull()
                }
                if (restored == null) {
                    toastShort(R.string.share_checkpoint_unavailable)
                    finish()
                    return
                }
                if (restored.rejectedOwner != null) externalCheckpoint = admissionSession
                val editor = restored.editor
                val attachments = editor.attachments.filter { ComposeAttachments.ownedPart(this, it.first)?.isFile == true }
                if (attachments.size != editor.attachments.size && !legacyExternalFence) {
                    toastShort(R.string.share_checkpoint_unavailable)
                    pendingAttachments.addAll(attachments)
                    finish()
                    return
                }
                if (legacyExternalFence) {
                    legacyPartsComplete = legacyPartsComplete && attachments.size == editor.attachments.size
                    pendingAttachments.addAll(editor.attachments)
                } else pendingAttachments.addAll(attachments)
                binding.bodyInput.setText(editor.text)
                binding.bodyInput.setSelection(editor.start.coerceIn(0, editor.text.length),
                    editor.end.coerceIn(0, editor.text.length))
                editor.recipients.filterTo(recipients, ::isValidRecipient)
                binding.recipientInput.setText(editor.query)
                binding.recipientInput.setSelection(editor.query.length)
                if (editor.mode == GroupMode.GROUP_MMS || editor.mode == GroupMode.BROADCAST) groupMode = editor.mode
                externalShareFinished = restored.finished
                handledShareUris.addAll(restored.handled)
                needsShareTarget = restored.needsTarget
                if (privateExternalShare && !externalShareFinished) handleIncomingIntent(restoreShare = true)
            }
        } else {
            usesNewDraft = savedInstanceState?.getBoolean("uses_new_draft")
                ?: (!externalEntry && intent.action == null)
            if (usesNewDraft) {
                newDraftGeneration = savedInstanceState?.takeIf { it.containsKey("new_draft_generation") }
                    ?.getLong("new_draft_generation") ?: prefs.storedDraft(NEW_DRAFT_ID).generation
            }
            if (savedInstanceState == null) {
                handleIncomingIntent()
                if (usesNewDraft && recipients.isEmpty() && binding.bodyInput.text.isNullOrBlank() && pendingAttachments.isEmpty()) {
                    val p = Prefs.get(this)
                    val draft = checkNotNull(regularEditorBaseline)
                    newDraftGeneration = draft.generation
                    binding.bodyInput.setText(draft.text)
                    binding.bodyInput.setSelection(draft.start, draft.end)
                    pendingAttachments.addAll(DraftPrompt.decode(draft.attachments))
                    val legacy = draft.recipients == null && draft.generation == 0L
                    val committed = draft.recipients ?: if (legacy) newDraftState.getString("recipients", "").orEmpty() else ""
                    committed.split('|').filterTo(recipients) { isValidRecipient(it) }
                    groupMode = draft.groupMode ?: if (legacy) newDraftState.getInt("group_mode", groupMode) else groupMode
                    if (draft.recipientQuery.isNotBlank()) {
                        binding.recipientInput.setText(draft.recipientQuery)
                        binding.recipientInput.setSelection(draft.recipientQuery.length)
                    }
                }
            } else {
                savedInstanceState.getStringArrayList("recipients")?.let { recipients.addAll(it) }
                pendingAttachments.addAll(DraftPrompt.decode(savedInstanceState.getString("attachments").orEmpty()))
                groupMode = savedInstanceState.getInt("group_mode", groupMode)
                externalShareFinished = savedInstanceState.getBoolean("share_finished")
                savedInstanceState.getStringArrayList("handled_share_uris")?.let(handledShareUris::addAll)
            }
        }
        if (pendingAttachments.isNotEmpty()) updateAttachChip()
        // a plain "New message" opens as ONE pick screen: the
        // name/number box on top, every contact below, filtered as he types.
        // Picking a contact (or confirming a typed number) opens the chat.
        pickMode = recipients.isEmpty() && !isShareIntent() &&
            pendingAttachments.isEmpty() &&
            binding.bodyInput.text.isNullOrBlank()
        updateComposeSoftkeys()
        // the pick screen's final layout (list area + its
        // soft keys) from the very first frame; the contacts fill in when
        // loaded. Before, the first frames had the message-box layout and
        // the soft-key bar appeared only when the list came up.
        if (pickMode) setSuggestionsShown(true)
        softkeys?.refreshVisibility()
        updateRecipientLabel()
        binding.recipientInput.requestFocus()
        // shared from another app (gallery etc.) with no number given: let him
        // pick an existing chat first, or "New number…" to stay on this screen
        originalEditorLoaded = true
        val owner = admissionOwner
        if (legacyExternalFence) {
            holdAdmission(R.string.compose_admission_legacy_review)
        } else if (owner != null && ComposeAdmissionInProcess.running.value.containsKey(owner)) {
            holdAdmission(R.string.compose_admission_pending)
            observeAdmission(owner)
        } else if (needsShareTarget || !privateExternalShare && savedInstanceState == null &&
            isShareIntent() && recipients.isEmpty()) showShareTarget()
    }

    private fun isShareIntent() =
        intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE

    /** Copy job for shared media; a chosen chat waits for it to finish. */
    private var stagingJob: kotlinx.coroutines.Job? = null
    private var externalShareFinished = false
    private var externalShareJob: kotlinx.coroutines.Job? = null
    private val handledShareUris = linkedSetOf<String>()
    private var resumeSharedStaging = false
    private var suggestionGeneration = 0L
    private var pendingSuggestion: Runnable? = null
    private var pendingSuggestionPosition: Int? = null
    private var pendingSuggestionOrigin: View? = null

    /** Share target: full-screen chat list, "New number…"
     *  first, Cancel on the RIGHT soft key. */
    private fun showShareTarget() {
        ChatTargetPicker.show(
            this, getString(R.string.share_to),
            // stay here: type a number / pick a contact as before
            onNew = { needsShareTarget = false; binding.recipientInput.requestFocus() },
            onCancel = { cancelShare() },
        ) { c -> needsShareTarget = false; shareInto(c) }
    }

    private fun cancelShare() {
        draftDone = true
        stagingJob?.cancel()
        if (!privateExternalShare) {
            clearNewDraft()
            pendingAttachments.forEach { ComposeAttachments.ownedPart(this, it.first)?.delete() }
            pendingAttachments.clear()
        }
        finish()
    }

    /** Only transfer ownership after a named private handoff and a successful launch. */
    private fun shareInto(picked: com.shomer.messages.data.ConversationEntity) {
        if (submitting) return
        submitting = true
        binding.bodyInput.isEnabled = false
        lifecycleScope.launch {
            try {
                stagingJob?.join()
                val att = pendingAttachments.toList()
                val text = binding.bodyInput.text?.toString().orEmpty()
                val convoId = picked.id
                val target = repo.db.conversations().byId(convoId)
                    ?.takeIf { ThreadShareHandoff.sameDestination(picked, it) } ?: throw ThreadShareHandoff.Unavailable()
                val share = ThreadShareHandoff.stage(this@ComposeActivity, target, text, att)
                try {
                    if (!ChatNavigation.open(this@ComposeActivity, ChatRoute(convoId,
                            atBox = true, shareToken = share.token))) throw ThreadShareHandoff.Unavailable()
                } catch (e: Exception) {
                    // A failed launch leaves the original composer untouched.
                    withContext(NonCancellable + Dispatchers.IO) {
                        ThreadShareHandoff.discard(applicationContext, convoId, share)
                    }
                    throw e
                }
                draftDone = true
                pendingAttachments.clear()
                val app = applicationContext
                repo.scope.launch {
                    val prefs = Prefs.get(app)
                    for (attachment in att) {
                        val file = ComposeAttachments.ownedPart(app, attachment.first) ?: continue
                        if (repo.db.parts().countByPath(file.absolutePath) == 0) {
                            prefs.ifNoDraftPartReference(file.absolutePath) {
                                PrivateComposeAdmissionStore.journal(app).ifUnownedPart(file.name) { file.delete() }
                            }
                        }
                    }
                }
                finish()
            } catch (e: CancellationException) {
                throw e
            } catch (_: ThreadShareHandoff.AlreadyPending) {
                toastShort(R.string.thread_share_already_pending)
            } catch (_: ThreadShareHandoff.TooLarge) {
                toastShort(R.string.thread_share_too_large)
            } catch (_: Exception) {
                toastShort(R.string.thread_share_not_sent)
            } finally {
                binding.bodyInput.isEnabled = true
                submitting = false
            }
        }
    }

    /** Returns true (and finishes) if we handed off to a thread. */
    /** Runs before setContentView. Parses the sms:/smsto: intent directly (no
     *  UI state yet) and, if it's a single-recipient dialer send with no body
     *  or attachment, launches that thread and finishes without ever showing
     *  the compose screen. Returns true if it handed off. */
    private fun routeDialerHandoffEarly(): Boolean {
        val fromDialer = intent.action == Intent.ACTION_SENDTO ||
            intent.action == Intent.ACTION_VIEW
        if (!fromDialer) return false
        val data = intent.data ?: return false
        val scheme = data.scheme?.lowercase()
        if (scheme != "sms" && scheme != "smsto" && scheme != "mms" && scheme != "mmsto") return false
        val raw = data.encodedSchemeSpecificPart.orEmpty()
        val numbersPart = raw.substringBefore('?')
        val nums = numbersPart.split(";", ",").map {
            Uri.decode(it.trim())
        }.filter(::isValidRecipient)
        if (nums.size != 1) return false
        // a body= in the URI or a shared EXTRA_TEXT means the user has content
        // to review — let the full compose screen handle those
        val query = raw.substringAfter('?', "")
        val hasBody = query.split('&').any { it.startsWith("body=") && it.length > 5 }
        if (hasBody) return false
        if (intent.getStringExtra(Intent.EXTRA_TEXT) != null) return false
        if (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE) return false
        val number = nums.first()
        lifecycleScope.launch {
            val convo = repo.getOrCreateConversation(listOf(number))
            // This recipient-only trampoline has no editor content to keep.
            // Even a busy/failed route must return to the caller, not leave a
            // window that deliberately skipped setContentView.
            ChatNavigation.open(this@ComposeActivity, ChatRoute(convo.id, atBox = true))
            finish()
            overridePendingTransition(0, 0)
        }
        return true
    }

    /** A free-typed recipient must look like a phone number (3+ digits,
     *  optional +()-. separators) or an email — random letters are refused. */
    private fun isValidRecipient(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty()) return false
        if (t.contains("@")) {
            return Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$").matches(t)
        }
        if (!Regex("^[+]?[0-9()\\-\\s.]+$").matches(t)) return false
        return t.count { it.isDigit() } >= 3
    }

    private fun isChildOf(v: android.view.View, parent: android.view.View): Boolean {
        var cur: android.view.ViewParent? = v.parent
        while (cur != null) {
            if (cur === parent) return true
            cur = (cur as? android.view.View)?.parent ?: return false
        }
        return false
    }

    private fun handleIncomingIntent(restoreShare: Boolean = false) {
        try {
            val data: Uri? = intent.data
            if (data?.scheme?.lowercase() in setOf("sms", "smsto", "mms", "mmsto") &&
                (intent.action == Intent.ACTION_SENDTO || intent.action == Intent.ACTION_VIEW)) {
                // sms:+1234567 URIs are OPAQUE — getQueryParameter() throws on them
                // (this is what crashed the dialer's "send message" hand-off).
                // Parse the raw scheme-specific part by hand instead.
                val raw = data?.encodedSchemeSpecificPart.orEmpty()
                val numbersPart = raw.substringBefore('?')
                numbersPart.split(";", ",").map {
                    Uri.decode(it.trim())
                }.filter(::isValidRecipient).forEach {
                    if (recipients.none { r -> PhoneUtils.normalize(r) == PhoneUtils.normalize(it) }) {
                        recipients.add(it)
                    }
                }
                val query = raw.substringAfter('?', "")
                query.split('&').firstOrNull { it.startsWith("body=") }?.let {
                    val body = try {
                        java.net.URLDecoder.decode(it.removePrefix("body="), "UTF-8")
                    } catch (_: Exception) { it.removePrefix("body=") }
                    binding.bodyInput.setText(body)
                }
            }
            if (!restoreShare) (intent.getStringExtra(Intent.EXTRA_TEXT)
                ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString())?.let { binding.bodyInput.setText(it) }
            // shared FROM other apps (gallery etc.): stage the media as attachments
            val streams = ArrayList<Uri>()
            if (intent.action == Intent.ACTION_SEND) {
                @Suppress("DEPRECATION")
                (intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)?.let { streams.add(it) }
            } else if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                    ?.let { streams.addAll(it) }
            }
            // some galleries put the shared items only in ClipData
            if (isShareIntent()) intent.clipData?.let { cd ->
                for (i in 0 until minOf(cd.itemCount, 64)) cd.getItemAt(i).uri?.let { if (it !in streams) streams.add(it) }
            }
            if (streams.isNotEmpty()) stageIncomingUris(streams, externalEntry)
            else externalShareFinished = isShareIntent()
        } catch (_: Exception) {
            // never crash on a malformed external intent — open blank instead
        }
        updateRecipientLabel()
    }

    /** true while the screen is the one-step contact picker
     *  (no recipient chosen yet). "Add more" leaves it for a group. */
    private var pickMode = false

    private fun focusedSuggestion(): ContactsHelper.Contact? {
        val f = currentFocus ?: return null
        if (!isChildOf(f, binding.suggestionList)) return null
        val pos = binding.suggestionList.findContainingViewHolder(f)?.bindingAdapterPosition ?: -1
        return suggestionAdapter.itemAt(pos)
    }

    /** OK / Start in the box: a typed number (or e-mail) starts that chat;
     *  a typed name starts the chat with the best-matching contact. */
    private fun confirmTypedInPick() {
        val typed = binding.recipientInput.text?.toString()?.trim().orEmpty()
        if (typed.isBlank()) {
            com.shomer.messages.ui.DsmsToast.makeText(this, R.string.pick_type_first,
                android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        if (isValidRecipient(typed)) {
            recipients.add(typed)
            binding.recipientInput.setText("")
            start()
            return
        }
        val first = suggestionAdapter.itemAt(0)
        if (first != null && suggestionAdapter.itemCount == 1) pick(first)
        else if (first != null) {
            moveSuggestionFocus(0, binding.recipientInput)
        } else {
            com.shomer.messages.ui.DsmsToast.makeText(
                this, getString(R.string.invalid_recipient, typed),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun startFromPick() {
        val c = focusedSuggestion()
        if (c != null) pick(c) else confirmTypedInPick()
    }

    /** Left soft key "Add more": keep this person and add others (group). */
    private fun addMoreFromPick() {
        val c = focusedSuggestion()
        val typed = binding.recipientInput.text?.toString()?.trim().orEmpty()
        pickMode = false
        when {
            c != null -> pick(c)
            typed.isNotBlank() -> addTypedRecipient()
        }
        updateComposeSoftkeys()
        filterSuggestions(binding.recipientInput.text?.toString().orEmpty())
        binding.recipientInput.requestFocus()
    }

    private fun filterSuggestions(q: String) {
        if (admissionHeld) return
        cancelSuggestionFocus()
        recipientPress = null
        suggestionSearch?.cancel()
        val generation = ++queryGeneration
        val picking = pickMode
        // Contact refresh may restart the same query, but a different editor
        // value or picker presentation cannot inherit an earlier Down press.
        suggestionEntry.retainFor(q, picking)
        val index = contactIndex
        val typed = q.trim()
        val lower = typed.lowercase()
        val digits = typed.filter(Char::isDigit)
        val matchT9 = prefs.t9ContactMatch
        val addLabel = getString(R.string.add_number_row)
        if (suggestionsSuppressed && q != suppressedQuery) suggestionsSuppressed = false
        suggestionAdapter.submit(emptyList())
        if (typed.isBlank() && !picking || suggestionsSuppressed) {
            suggestionEntry.clear()
            setSuggestionsShown(false)
            return
        }
        // Pending results have no selectable old target. Keep the recipient controls, not Send.
        setSuggestionsShown(true)
        suggestionSearch = lifecycleScope.launch {
            val matches = withContext(Dispatchers.Default) {
                val checkDigits = digits.length >= 2
                if (typed.isBlank()) index.map { it.contact } else {
                    val groups = List(3) { ArrayList<ContactsHelper.Contact>() }
                    val normalized = PhoneUtils.normalize(typed)
                    var hasExactNumber = false
                    for ((i, row) in index.withIndex()) {
                        if (i % 64 == 0) coroutineContext.ensureActive()
                        if (!row.name.contains(lower) && !(checkDigits &&
                                (row.digits.contains(digits) || matchT9 && row.t9.contains(digits)))) continue
                        val rank = when {
                            row.name.startsWith(lower) || checkDigits &&
                                (row.digits.startsWith(digits) || matchT9 && row.t9.startsWith(digits)) -> 0
                            row.names.any { it.startsWith(lower) } || checkDigits && matchT9 &&
                                row.t9Names.any { it.startsWith(digits) } -> 1
                            else -> 2
                        }
                        groups[rank].add(row.contact)
                        if (row.identity == normalized) hasExactNumber = true
                    }
                    buildList {
                        if (!hasExactNumber && isValidRecipient(typed)) add(ContactsHelper.Contact(addLabel, typed))
                        groups.forEach { addAll(it) }
                    }
                }
            }
            if (generation != queryGeneration || pickMode != picking || suggestionsSuppressed ||
                binding.recipientInput.text?.toString().orEmpty() != q) return@launch
            suggestionAdapter.hlQuery = lower
            suggestionAdapter.hlDigits = digits
            suggestionAdapter.hlT9 = matchT9
            suggestionAdapter.submit(matches)
            setSuggestionsShown(picking || matches.isNotEmpty())
            val enter = suggestionEntry.consume(q, picking)
            if (enter && matches.isNotEmpty() && binding.recipientInput.hasFocus() && hasWindowFocus()) {
                moveSuggestionFocus(0, binding.recipientInput)
            }
        }
    }

    private fun pick(c: ContactsHelper.Contact) {
        if (submitting || choosingNumber) return
        if (c !in contacts || !ContactsHelper.hasPermission(this)) {
            selectNumber(c.number, pickMode)
            return
        }
        val openChat = pickMode
        val query = binding.recipientInput.text?.toString().orEmpty()
        choosingNumber = true
        lifecycleScope.launch {
            var showingChoice = false
            try {
                val choices = withContext(Dispatchers.IO) { contactNumberChoices(c) }
                if (!hasWindowFocus() || pickMode != openChat ||
                    binding.recipientInput.text?.toString().orEmpty() != query) return@launch
                if (choices.size < 2) {
                    choosingNumber = false
                    selectNumber(c.number, openChat)
                    return@launch
                }
                val dialog = DsmsAlertBuilder(this@ComposeActivity)
                    .setTitle(c.name)
                    .setItems(choices.map { (number, label) -> if (label.isBlank()) number else "$number  ·  $label" }.toTypedArray()) { _, option ->
                        if (pickMode == openChat && binding.recipientInput.text?.toString().orEmpty() == query) {
                            choosingNumber = false
                            selectNumber(choices[option].first, openChat)
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null).show()
                showingChoice = true
                dialog.setOnDismissListener { choosingNumber = false }
                return@launch
            } catch (e: CancellationException) {
                throw e
            } finally {
                // While the modal chooser is visible the parent cannot select a
                // second row. For a failed lookup or a changed query, unlock now.
                if (!showingChoice) choosingNumber = false
            }
        }
    }

    private fun contactNumberChoices(contact: ContactsHelper.Contact): List<Pair<String, String>> = runCatching {
        val phone = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        // Match the exact provider row shown, not a loose phone lookup that
        // could match a different contact with the same phone suffix.
        val idColumn = android.provider.ContactsContract.CommonDataKinds.Phone.CONTACT_ID
        val numberColumn = android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER
        val nameColumn = android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
        val typeColumn = android.provider.ContactsContract.CommonDataKinds.Phone.TYPE
        val labelColumn = android.provider.ContactsContract.CommonDataKinds.Phone.LABEL
        val ids = contentResolver.query(phone, arrayOf(idColumn), "$numberColumn = ? AND $nameColumn = ?",
            arrayOf(contact.number, contact.name), null)?.use { c ->
            buildSet { while (c.moveToNext()) add(c.getLong(0)) }
        }.orEmpty()
        val id = ids.singleOrNull() ?: return emptyList()
        contentResolver.query(phone, arrayOf(numberColumn, typeColumn, labelColumn), "$idColumn = ?",
            arrayOf(id.toString()), null)?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    val number = c.getString(0)?.takeIf(::isValidRecipient) ?: continue
                    val label = android.provider.ContactsContract.CommonDataKinds.Phone.getTypeLabel(
                        resources, c.getInt(1), c.getString(2)
                    ).toString()
                    add(number to label)
                }
            }
        }.orEmpty().distinctBy { PhoneUtils.normalize(it.first) }
    }.getOrDefault(emptyList())

    private fun selectNumber(number: String, openChat: Boolean) {
        if (!isValidRecipient(number) || submitting) return
        if (recipients.none { PhoneUtils.normalize(it) == PhoneUtils.normalize(number) }) {
            recipients.add(number)
        }
        if (openChat) {
            // one step: the chosen person's chat opens right away
            binding.recipientInput.setText("")
            start()
            return
        }
        binding.recipientInput.setText("")
        suggestionAdapter.submit(emptyList())
        setSuggestionsShown(false)
        updateRecipientLabel()
        // keep typing where the user was — not on the back arrow
        binding.recipientInput.requestFocus()
    }

    private fun addTypedRecipient(): Boolean {
        val typed = binding.recipientInput.text?.toString()?.trim().orEmpty()
        if (typed.isBlank()) return true
        if (recipients.none { PhoneUtils.normalize(it) == PhoneUtils.normalize(typed) }) {
            if (!isValidRecipient(typed)) {
                com.shomer.messages.ui.DsmsToast.makeText(
                    this, getString(R.string.invalid_recipient, typed),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                return false
            }
            recipients.add(typed)
        }
        binding.recipientInput.setText("")
        setSuggestionsShown(false)
        updateRecipientLabel()
        return true
    }

    private fun removeRecipientDialog() {
        if (recipients.isEmpty()) return
        val labels = recipients.map { addr ->
            val name = contacts.firstOrNull {
                PhoneUtils.normalize(it.number) == PhoneUtils.normalize(addr)
            }?.name
            if (name != null) "$name  ($addr)" else addr
        }
        DsmsAlertBuilder(this)
            .setTitle(R.string.remove_recipient)
            .setItems(labels.toTypedArray()) { _, which ->
                recipients.removeAt(which)
                updateRecipientLabel()
            }
            .show()
    }

    private fun updateRecipientLabel() {
        val names = recipients.map { addr -> contactNamesByIdentity[PhoneUtils.normalize(addr)] ?: addr }
        binding.recipientChips.text =
            if (names.isEmpty()) getString(R.string.no_recipients)
            else names.joinToString(", ")
        binding.recipientChips.setOnClickListener { removeRecipientDialog() }
        binding.btnGroupMode.visibility =
            if (recipients.size > 1 && binding.suggestionList.visibility != View.VISIBLE) View.VISIBLE else View.GONE
        binding.btnGroupMode.text = getString(
            R.string.group_mode_line,
            getString(
                if (groupMode == GroupMode.GROUP_MMS) R.string.mode_group_mms_short
                else R.string.mode_broadcast_short
            )
        )
    }

    private fun pickAttachment() {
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
                    5 -> EmojiPicker.show(this, binding.bodyInput)
                    6 -> QuickReplies.showPicker(this) { r ->
                        QuickReplies.insert(binding.bodyInput, r)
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
     *  Results come back through the same 211 handler as pickMedia.
     *  (Copied from ThreadActivity for the one "Photo/Video" item.) */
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
            startActivityForResult(i, 211)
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
        try {
            val pick = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = mime
                InAppPickers.askMultiple(this)
            }
            val chooser = Intent.createChooser(pick, getString(R.string.softkey_attach))
            if (capture != null) {
                chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(capture))
            }
            @Suppress("DEPRECATION")
            startActivityForResult(chooser, 211)
        } catch (_: Exception) {}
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
        AudioRecorderDialog.show(this, maxBytes = { VoiceRecordingBudget.available(this, pendingAttachments, binding.bodyInput.text.toString()) }) { path, mime, name ->
            if (com.shomer.messages.util.AttachLimits.fits(this, pendingAttachments, mime, java.io.File(path).length())) {
                pendingAttachments.add(Triple(path, mime, name)); updateAttachChip()
            } else {
                ComposeAttachments.ownedPart(this, path)?.delete()
                toastShort(R.string.attachment_too_large)
            }
        }
    }

    private val cameraCapture = CameraCapture()
    private fun cameraOwner(): String? = if (draftDone) null else if (!usesNewDraft) "transient-compose"
    else newDraftGeneration?.takeIf { prefs.storedDraft(NEW_DRAFT_ID).generation == it }?.let { "new:$it" }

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
                startActivityForResult(direct, 211)
                return
            } catch (_: Exception) {}
        }
        FileBrowserDialog.show(this,
            listOf(".jpg", ".jpeg", ".png", ".gif", ".webp", ".mp4", ".3gp", ".m4a", ".amr", ".mp3", ".ogg", ".vcf"),
            { uri, _ -> deliverPicked(listOf(uri)) })
    }

    /** Hand in-app picks to the same code as a picker app's result. */
    private fun deliverPicked(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        val data = Intent()
        val clip = android.content.ClipData.newRawUri("pick", uris[0])
        for (k in 1 until uris.size) clip.addItem(android.content.ClipData.Item(uris[k]))
        data.clipData = clip
        @Suppress("DEPRECATION")
        onActivityResult(211, RESULT_OK, data)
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
     *  normal attach handler, 211). Fallback: our own list. */
    private fun pickAudioFromMusicApp() {
        val music = InAppPickers.musicIntent(this)
        if (music != null) {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(music, 211)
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
            pendingAttachments.add(Triple(path, mime, name)); updateAttachChip()
        }
    }

    private var suggestionsSuppressed = false
    private var suppressedQuery = ""


    /** The suggestion list takes the screen down to the BOTTOM edge: message
     *  box, action row, group-mode button, attachment chip, and softkey bar
     *  all step aside while it's up, and return to their prior state after. */
    private fun cancelSuggestionFocus() {
        suggestionGeneration++
        val list = if (::binding.isInitialized) binding.suggestionList else null
        pendingSuggestion?.let { list?.removeCallbacks(it) }
        pendingSuggestion = null
        pendingSuggestionPosition = null
        pendingSuggestionOrigin = null
    }

    private fun moveSuggestionFocus(position: Int, origin: View) {
        val selected = suggestionAdapter.itemAt(position) ?: return
        cancelSuggestionFocus()
        val generation = suggestionGeneration
        val list = binding.suggestionList
        val adapter = suggestionAdapter
        pendingSuggestionPosition = position
        pendingSuggestionOrigin = origin
        var frames = 0
        val request = object : Runnable {
            override fun run() {
                if (generation != suggestionGeneration) return
                if (!hasWindowFocus() || currentFocus !== origin || !list.isShown ||
                    isFinishing || list.adapter !== adapter || adapter.itemAt(position) != selected) {
                    cancelSuggestionFocus()
                    return
                }
                val holder = list.findViewHolderForAdapterPosition(position)
                if (holder != null && holder.bindingAdapterPosition == position &&
                    (holder.itemView.hasFocus() || holder.itemView.requestFocus())) {
                    holder.itemView.let { it.requestRectangleOnScreen(
                        android.graphics.Rect(0, 0, it.width, it.height), false) }
                    cancelSuggestionFocus()
                } else if (++frames < 5) list.postOnAnimation(this)
                else cancelSuggestionFocus()
            }
        }
        pendingSuggestion = request
        val holder = list.findViewHolderForAdapterPosition(position)
        if (holder == null) list.scrollToPosition(position)
        request.run()
    }

    private fun setSuggestionsShown(shown: Boolean) {
        if (!shown) cancelSuggestionFocus()
        if (shown != binding.suggestionList.isShown) softkeys?.cancelKeyPresses()
        val wasShown = binding.suggestionList.visibility == View.VISIBLE
        binding.suggestionList.visibility = if (shown) View.VISIBLE else View.GONE
        if (shown && !wasShown) {
            // a fresh entry starts from the TOP of the results
            binding.suggestionList.scrollToPosition(0)
        }
        if (shown) {
            // the ScrollView carries layout_weight=1 — IT is what held half
            // the screen while its content hid; the whole thing steps aside
            binding.bodyScroll.visibility = View.GONE
            binding.sendRow.visibility = View.GONE
            binding.btnGroupMode.visibility = View.GONE
            binding.attachChip.visibility = View.GONE
            // the pick screen keeps its labelled soft keys (Add more / Start)
            binding.softkeyBar.root.visibility =
                if (pickMode && softkeys?.shouldShow() == true) View.VISIBLE else View.GONE
        } else {
            binding.bodyScroll.visibility = View.VISIBLE
            binding.sendRow.visibility = View.VISIBLE
            binding.btnGroupMode.visibility = if (recipients.size > 1) View.VISIBLE else View.GONE
            binding.attachChip.visibility = if (pendingAttachments.isEmpty()) View.GONE else View.VISIBLE
            binding.softkeyBar.root.visibility =
                if (softkeys?.shouldShow() == true) View.VISIBLE else View.GONE
        }
    }

    private val composeBackPress = ComposeBackPress()

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            composeBackPress.interrupt()
            suggestionEntry.clear()
            cancelSuggestionFocus()
        }
        return super.dispatchTouchEvent(event)
    }

    @Deprecated("Deprecated in Java")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!::binding.isInitialized || admissionHeld) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
            event.keyCode != KeyEvent.KEYCODE_BACK) composeBackPress.interrupt()
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode != KeyEvent.KEYCODE_DPAD_DOWN) {
            suggestionEntry.clear()
            if (event.keyCode != KeyEvent.KEYCODE_DPAD_UP || binding.recipientInput.hasFocus()) {
                cancelSuggestionFocus()
            }
        }
        if (holdToRecord.dispatch(event)) return true
        if (binding.recipientInput.hasFocus() && Dpad.isOk(event.keyCode)) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0 && !event.isCanceled && hasWindowFocus()) {
                    recipientPress = RecipientPress(event.keyCode, event.deviceId, event.downTime,
                        binding.recipientInput.text?.toString().orEmpty(), pickMode)
                }
                KeyEvent.ACTION_UP -> {
                    val press = recipientPress
                    recipientPress = null
                    if (!event.isCanceled && hasWindowFocus() && press == RecipientPress(event.keyCode, event.deviceId,
                            event.downTime, binding.recipientInput.text?.toString().orEmpty(), pickMode)) {
                        confirmRecipientInput()
                    }
                }
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN) recipientPress = null
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && binding.recipientInput.hasFocus() &&
            binding.suggestionList.isShown) {
            if (event.isCanceled) {
                suggestionEntry.clear()
                cancelSuggestionFocus()
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0 && hasWindowFocus() &&
                    suggestionAdapter.itemCount == 0 && suggestionSearch?.isActive == true
                ) suggestionEntry.request(binding.recipientInput.text?.toString().orEmpty(), pickMode)
                val pending = pendingSuggestionPosition?.takeIf { pendingSuggestionOrigin === binding.recipientInput }
                val next = if (pending == null) 0 else (pending + 1).coerceAtMost(suggestionAdapter.itemCount - 1)
                if (next >= 0 && next != pending) moveSuggestionFocus(next, binding.recipientInput)
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN) suggestionEntry.clear()
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            val key = KeypadPressIdentity(event.keyCode, event.deviceId, event.downTime)
            val mode = when {
                pickMode -> ComposeBackPress.Mode.PICKER
                binding.suggestionList.visibility == View.VISIBLE -> ComposeBackPress.Mode.SUGGESTIONS
                else -> ComposeBackPress.Mode.PLATFORM
            }
            val available = hasWindowFocus() && !event.isCanceled
            val action = when (event.action) {
                KeyEvent.ACTION_DOWN -> composeBackPress.down(key, mode, event.repeatCount, available)
                KeyEvent.ACTION_UP -> composeBackPress.up(key, mode, available)
                else -> ComposeBackPress.Action.PLATFORM
            }
            when (action) {
                ComposeBackPress.Action.HIDE_SUGGESTIONS -> {
                    suggestionsSuppressed = true
                    queryGeneration++
                    suggestionSearch?.cancel()
                    suggestionEntry.clear()
                    suppressedQuery = binding.recipientInput.text?.toString().orEmpty()
                    setSuggestionsShown(false)
                    binding.recipientInput.requestFocus()
                    return true
                }
                ComposeBackPress.Action.EXIT_PICKER -> { goBack(); return true }
                ComposeBackPress.Action.CONSUME -> return true
                ComposeBackPress.Action.PLATFORM -> Unit
            }
        }
        // D-pad-up from the button below the list re-enters it at the LAST row
        if (event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_DPAD_UP &&
            binding.suggestionList.visibility == View.VISIBLE &&
            currentFocus === binding.btnGroupMode
        ) {
            val last = (binding.suggestionList.adapter?.itemCount ?: 0) - 1
            if (last >= 0) {
                moveSuggestionFocus(last, binding.btnGroupMode)
                return true
            }
        }
        // D-pad through the suggestion list: default focus search only reaches
        // laid-out children, so focus escaped to the group-mode button after
        // the last VISIBLE row and the rest of the list was unreachable. Move
        // selection manually and scroll as needed.
        if (event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                event.keyCode == KeyEvent.KEYCODE_DPAD_UP) &&
            binding.suggestionList.visibility == View.VISIBLE
        ) {
            val focused = currentFocus
            if (focused != null && isChildOf(focused, binding.suggestionList)) {
                val holder = binding.suggestionList.findContainingViewHolder(focused)
                val pos = pendingSuggestionPosition?.takeIf { pendingSuggestionOrigin === focused }
                    ?: holder?.bindingAdapterPosition ?: -1
                val last = (binding.suggestionList.adapter?.itemCount ?: 0) - 1
                val next = if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) pos + 1 else pos - 1
                if (pos == 0 && next < 0) {
                    cancelSuggestionFocus()
                    binding.recipientInput.requestFocus()
                    return true
                }
                if (pos >= 0 && next in 0..last) {
                    moveSuggestionFocus(next, focused)
                    return true
                }
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            val chipsVisible = binding.recipientChips.isShown && recipients.isNotEmpty()
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (binding.btnBack.hasFocus() && chipsVisible &&
                        binding.recipientChips.requestFocus()
                    ) return true
                    if (binding.recipientChips.hasFocus() &&
                        binding.recipientInput.requestFocus()
                    ) return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (binding.recipientInput.hasFocus() && chipsVisible &&
                        binding.recipientChips.requestFocus()
                    ) return true
                    if (binding.recipientChips.hasFocus() &&
                        binding.btnBack.requestFocus()
                    ) return true
                    if (binding.btnGroupMode.hasFocus() &&
                        binding.recipientInput.requestFocus()
                    ) return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        regularEditorLease?.let { liveRegularEditors.detach(it, admissionSession) }
        if (isFinishing) cameraCapture.abandon(this)
        holdToRecord.cancel()
        val token = forwardToken
        if (token != null && forwardOwner != null) {
            ForwardHandoff.close(this, token, forget = isFinishing && draftDone)
            if (discardForward) pendingAttachments.forEach { ComposeAttachments.ownedPart(this, it.first)?.delete() }
        }
        if (privateStandaloneEditor && isFinishing && !admissionHeld) {
            stagingJob?.cancel()
            externalCheckpoint?.let {
                if (draftDone && ExternalShareSnapshot.isLinked(this, it))
                    ExternalShareSnapshot.retireResolved(this, it)
                else ExternalShareSnapshot.discard(this, it)
            }
            val abandoned = pendingAttachments.toList()
            if (::repo.isInitialized && abandoned.isNotEmpty()) {
                val app = applicationContext
                repo.scope.launch {
                    val prefs = Prefs.get(app)
                    for (attachment in abandoned) {
                        try {
                            val file = ComposeAttachments.ownedPart(app, attachment.first) ?: continue
                            if (repo.db.parts().countByPath(file.absolutePath) == 0) {
                                prefs.ifNoDraftPartReference(file.absolutePath) {
                                    PrivateComposeAdmissionStore.journal(app).ifUnownedPart(file.name) { file.delete() }
                                }
                            }
                        } catch (e: CancellationException) { throw e }
                          catch (_: Exception) { /* ownership unavailable: retain the file */ }
                    }
                }
            }
        }
        releasePrivateEditor()
        liveScreens.remove(this)
        super.onDestroy()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (admissionHeld) {
            if (requestCode == CameraCapture.REQ) cameraCapture.abandon(this)
            return
        }
        if (requestCode == 231 && resultCode == RESULT_OK) {
            data?.data?.let { stageContactVcf(it) }
            return
        }
        if (requestCode == CameraCapture.REQ) {
            cameraCapture.onResult(this, resultCode, data, { pendingAttachments }, ::cameraOwner, stagingJob) { p, m, n -> pendingAttachments.add(Triple(p, m, n)); updateAttachChip() }?.let { stagingJob = it }
            return
        }
        if (requestCode != 211 || resultCode != RESULT_OK) return
        val uris = ArrayList<Uri>()
        uris.addAll(InAppPickers.resultUris(this, data))
        if (uris.isEmpty()) return
        stageIncomingUris(uris)
    }

    /** Copies content URIs into app storage and stages them as attachments.
     *  Used by the attach picker AND by media shared from other apps. */
    private fun stageIncomingUris(uris: List<Uri>, external: Boolean = false) {
        val previous = stagingJob
        val job = lifecycleScope.launch {
            previous?.join()
            var skipped = (uris.size - 64).coerceAtLeast(0)
            for (uri in uris.take(64).distinct()) {
                // Save a bounded hash, not raw external URI strings in the activity bundle.
                val key = if (external) java.security.MessageDigest.getInstance("SHA-256")
                    .digest(uri.toString().toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) } else null
                if (key != null && key in handledShareUris) continue
                val result = if (pendingAttachments.size < com.shomer.messages.util.AttachLimits.MAX_ITEMS)
                    ComposeAttachments.stage(this@ComposeActivity, uri, pendingAttachments.toList(), external)
                    else null
                if (result == null) skipped++ else pendingAttachments.add(result)
                if (key != null) handledShareUris.add(key)
            }
            if (external) externalShareFinished = true
            updateAttachChip()
            if (skipped > 0) com.shomer.messages.ui.DsmsToast.makeText(
                this@ComposeActivity, getString(R.string.attach_skipped, skipped),
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
        stagingJob = job
        if (external) externalShareJob = job
    }

    private fun updateAttachChip() {
        if (pendingAttachments.isEmpty()) {
            binding.attachChip.visibility = View.GONE
            return
        }
        binding.attachChip.visibility = if (binding.suggestionList.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        binding.attachChip.text =
            if (pendingAttachments.size == 1)
                getString(R.string.attached_label, pendingAttachments[0].third)
            else getString(R.string.attached_n, pendingAttachments.size)
    }

    private fun manageAttachments() {
        if (submitting || pendingAttachments.isEmpty()) return
        val snapshot = pendingAttachments.toList()
        val labels = snapshot.map { it.third } + getString(R.string.remove_all)
        DsmsAlertBuilder(this)
            .setTitle(getString(R.string.attached_n, pendingAttachments.size))
            .setItems(labels.toTypedArray()) { _, which ->
                val chosen = snapshot.getOrNull(which)
                if (chosen == null) {
                    snapshot.forEach { item ->
                        if (pendingAttachments.remove(item)) pruneLooseEditorParts(listOf(item.first))
                    }
                    updateAttachChip()
                } else {
                    showDraftAttachmentActions(this, chosen) {
                        if (pendingAttachments.remove(chosen)) pruneLooseEditorParts(listOf(chosen.first))
                        updateAttachChip()
                    }
                }
            }
            .show()
    }

    private fun pickGroupMode() {
        val labels = arrayOf(getString(R.string.mode_broadcast), getString(R.string.mode_group_mms))
        val current = if (groupMode == GroupMode.GROUP_MMS) 1 else 0
        DsmsAlertBuilder(this)
            .setTitle(R.string.group_send_mode)
            .setSingleChoiceItems(labels, current) { d, which ->
                groupMode = if (which == 1) GroupMode.GROUP_MMS else GroupMode.BROADCAST
                updateRecipientLabel()
                d.dismiss()
            }
            .show()
    }

    private fun updateComposeSoftkeys(sk: Softkeys? = softkeys) {
        if (admissionHeld) {
            val left = when {
                legacyExternalFence -> getString(R.string.compose_legacy_keep_draft)
                admissionDestination != null -> getString(R.string.compose_admission_inspect)
                else -> null
            }
            sk?.set(left, null, getString(R.string.back),
                onLeft = { inspectAdmissionChat() }, onRight = { goBack() })
            return
        }
        if (pickMode) {
            sk?.set(
                getString(R.string.softkey_add_more), null, getString(R.string.softkey_start),
                onLeft = { addMoreFromPick() },
                onCenter = null,
                onRight = { startFromPick() }
            )
            return
        }
        val attachLabel = getString(R.string.softkey_menu)
        val attachAction = { AttachOrPaste.open(this, binding.bodyInput,
            onAttach = { pickAttachment() },
            onRecord = { recordAudioAttachment() },
            clear = clearText?.entry().orEmpty(),
            extra = if (!hasUnsent()) emptyList() else listOf(
                getString(R.string.draft_save_exit) to {
                    if (forwardToken != null && !privateStandaloneEditor) {
                        goBack()
                    } else if (if (privateStandaloneEditor) saveExternalAsDraft() else saveRegularDraft(showNow = true)) {
                        draftDone = true; goBack()
                    }
                },
                getString(R.string.draft_discard_item) to { discardNewDraft() })) }
        if (Prefs.get(this).sendOnLeft) {
            // send-on-left: mirrored — Send on the left softkey, attach on the
            // right; the on-screen + also remains next to the schedule button
            sk?.set(
                getString(R.string.softkey_send), null, attachLabel,
                onLeft = { start() },
                onCenter = null,
                onRight = attachAction
            )
        } else {
            sk?.set(
                attachLabel, null, getString(R.string.softkey_send),
                onLeft = attachAction,
                onCenter = null,
                onRight = { start() }
            )
        }
    }

    private fun prepareForChatNavigation(): Boolean {
        if (!::binding.isInitialized || draftDone || pickMode) return true
        if (submitting || stagingJob?.isActive == true || admissionHeld) return false
        if (!hasUnsent()) return true
        // A private or forwarded editor must complete its own explicit
        // save/transfer first. Its independent task is otherwise left alone.
        if (forwardToken != null || privateStandaloneEditor) return false
        // Checkpoint without marking the live editor done: a later guard or
        // activity launch can fail and the user must retain edit ownership.
        return saveRegularDraft(showNow = true, durable = true)
    }

    /** Something here is not in the ordinary draft and would go with this screen. */
    private fun holdsOwnContent() = !isFinishing && !draftDone && ::binding.isInitialized &&
        (admissionHeld || (privateStandaloneEditor || forwardToken != null) && hasUnsent())

    /** Green key: sends (as the Send softkey does) only while the text box has focus; else nothing. */
    override fun onGreenKey() {
        if (!::binding.isInitialized || admissionHeld || pickMode) return
        if (GreenKeyPolicy.inChat(binding.bodyInput.hasFocus(), null) == GreenKeyPolicy.Action.Send) start()
    }

    private fun goBack() {
        if (admissionHeld) {
            moveTaskToBack(true) // retain the recovery screen, not its destructive finish path
            return
        }
        if (submitting) return
        if (privateStandaloneEditor && !draftDone && hasUnsent()) {
            if (saveExternalAsDraft()) {
                draftDone = true
            } else {
                // A sibling owns the regular draft slot. Keep this exact editor
                // in its own private checkpoint and leave its task recoverable.
                if (checkpointStandalone() != null) {
                    toastShort(R.string.compose_independent_draft_kept)
                    moveTaskToBack(true)
                }
                return
            }
        }
        if (forwardToken != null && !draftDone) {
            val keep = hasUnsent()
            val body = binding.bodyInput.text?.toString().orEmpty()
            val store = Prefs.get(this)
            if (keep && !store.installDraftIfEmpty(NEW_DRAFT_ID, body,
                    DraftPrompt.encode(pendingAttachments), binding.bodyInput.selectionStart,
                    binding.bodyInput.selectionEnd, recipients.distinct().joinToString("|"),
                    binding.recipientInput.text?.toString()?.trim().orEmpty(), groupMode, durable = true)) {
                if (!store.storedDraft(NEW_DRAFT_ID).hasContent) {
                    toastShort(R.string.forward_handoff_not_saved)
                    return
                }
                DsmsAlertBuilder(this).setMessage(R.string.forward_keep_other_draft)
                    .setPositiveButton(R.string.remove) { _, _ ->
                        discardForward = true
                        draftDone = true
                        goBack()
                    }.setNegativeButton(android.R.string.cancel, null).show()
                return
            }
            draftDone = true
        }
        if (!privateStandaloneEditor && forwardToken == null && !draftDone && !pickMode &&
            ::binding.isInitialized && hasUnsent()) {
            if (!saveRegularDraft(showNow = true)) return
            draftDone = true
        }
        if (isTaskRoot) {
            startActivity(Intent(this, MainActivity::class.java))
        }
        finish()
    }

    override fun onBackPressed() {
        goBack()
    }

    // ---- drafts on the New message screen ----
    /** set once sent / saved / discarded: onPause then saves nothing */
    private var draftDone = false
    private val regularDraftSaveFeedback = RegularDraftSaveFeedback()

    private fun hasUnsent() = !binding.bodyInput.text.isNullOrBlank() || pendingAttachments.isNotEmpty()

    /** Save what is typed: to the recipient's chat (it shows in the list as
     *  "Draft: …"), or, with no recipient yet, as the New message draft that
     *  comes back next time. Empty boxes save nothing (no ghost chats). */
    private fun saveExternalAsDraft(): Boolean {
        if (stagingJob?.isActive == true) return false
        if (!hasUnsent() || legacyExternalFence && !legacyPartsComplete) {
            toastShort(R.string.share_checkpoint_unavailable)
            return false
        }
        val text = binding.bodyInput.text?.toString().orEmpty()
        val saved = prefs.installDraftIfEmpty(NEW_DRAFT_ID, text,
            DraftPrompt.encode(pendingAttachments), binding.bodyInput.selectionStart,
            binding.bodyInput.selectionEnd, recipients.distinct().joinToString("|"),
            binding.recipientInput.text?.toString()?.trim().orEmpty(), groupMode, durable = true)
        if (!saved) toastShort(R.string.share_checkpoint_unavailable)
        return saved
    }

    private fun saveNewDraft(durable: Boolean = false): Boolean {
        if (privateStandaloneEditor || admissionHeld || draftDone || pickMode || !::binding.isInitialized) return false
        if (externalEntry && isFinishing && !transferredAdmissionDraft) {
            // External content never replaces an unrelated New Message draft.
            return false
        }
        if (!usesNewDraft && !hasUnsent()) return false
        val body = binding.bodyInput.text?.toString().orEmpty()
        val atts = pendingAttachments.toList()
        val prefs = Prefs.get(this)
        val generation = newDraftGeneration ?: return false
        val baseline = regularEditorBaseline?.takeIf { it.generation == generation } ?: return false
        if (!usesNewDraft || regularEditorLease != generation) return false
        val keep = body.isNotBlank() || atts.isNotEmpty()
        // A query belongs in the query box after restore; only explicitly committed chips are recipients.
        val next = Prefs.StoredDraft(body, DraftPrompt.encode(atts),
            binding.bodyInput.selectionStart.coerceIn(0, body.length),
            binding.bodyInput.selectionEnd.coerceIn(0, body.length), generation,
            if (keep) recipients.distinct().joinToString("|") else "",
            if (keep) binding.recipientInput.text?.toString()?.trim().orEmpty() else "", groupMode)
        val saved = if (durable) prefs.saveThreadDraft(NEW_DRAFT_ID, baseline, next, durable = true)
            else prefs.saveDraftSnapshot(NEW_DRAFT_ID, generation, next.text, next.attachments,
                next.start, next.end, next.recipients, next.recipientQuery, next.groupMode, expected = baseline)
        if (!saved) return false
        regularEditorBaseline = next
        newDraftState.edit().clear().apply()
        return true
    }

    private fun canShowRegularDraftFailure() =
        ::binding.isInitialized && !privateStandaloneEditor && forwardToken == null &&
            !draftDone && !pickMode && !admissionHeld && hasUnsent()

    private fun saveRegularDraft(showNow: Boolean, durable: Boolean = false): Boolean {
        val saved = saveNewDraft(durable)
        val rejected = !saved && canShowRegularDraftFailure()
        if (regularDraftSaveFeedback.afterSave(rejected, showNow)) {
            toastShort(R.string.compose_regular_draft_save_failed)
        }
        return saved
    }

    private fun clearNewDraft() {
        if (!usesNewDraft) return
        val prefs = Prefs.get(this)
        val generation = newDraftGeneration ?: return
        if (!prefs.invalidateDraft(NEW_DRAFT_ID, generation)) return
        newDraftState.edit().clear().apply()
    }

    /** A recovered draft may name a file that Room or a durable admission also owns. */
    private fun pruneLooseEditorParts(paths: Collection<String>) {
        if (paths.isEmpty() || !::repo.isInitialized) return
        val queue = repo
        val app = applicationContext
        queue.scope.launch(Dispatchers.IO) {
            val storedDrafts = Prefs.get(app)
            val journal = PrivateComposeAdmissionStore.journal(app)
            for (path in paths) {
                try {
                    val file = ComposeAttachments.ownedPart(app, path) ?: continue
                    if (queue.db.parts().countByPath(file.absolutePath) == 0) {
                        storedDrafts.ifNoDraftPartReference(file.absolutePath) {
                            journal.ifUnownedPart(file.name) { file.delete() }
                        }
                    }
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { /* Retain files if ownership cannot be established. */ }
            }
        }
    }

    private fun discardNewDraft() {
        if (submitting) return
        draftDone = true
        stagingJob?.cancel()
        clearNewDraft()
        pruneLooseEditorParts(pendingAttachments.map { it.first })
        pendingAttachments.clear()
        binding.bodyInput.setText("")
        goBack()
    }

    private fun checkpointForward(allowHeld: Boolean = false) {
        val token = forwardToken ?: return
        val owner = forwardOwner ?: return
        if (admissionHeld && !allowHeld || draftDone || !::binding.isInitialized) return
        val state = ForwardHandoff.State(binding.bodyInput.text?.toString().orEmpty(),
            pendingAttachments.toList(), recipients.toList(), binding.recipientInput.text?.toString().orEmpty(),
            groupMode, binding.bodyInput.selectionStart, binding.bodyInput.selectionEnd)
        if (!runCatching { ForwardHandoff.save(this, token, owner, state) }.getOrDefault(false)) {
            toastShort(R.string.forward_handoff_not_saved)
        }
    }

    private fun checkpointStandalone(): String? {
        val owner = admissionOwner ?: return null
        if (!ownsPrivateEditor(owner)) return null
        val editor = ForwardHandoff.State(binding.bodyInput.text?.toString().orEmpty(),
            pendingAttachments.toList(), recipients.toList(), binding.recipientInput.text?.toString().orEmpty(),
            groupMode, binding.bodyInput.selectionStart, binding.bodyInput.selectionEnd)
        val state = ExternalShareSnapshot.State(editor, handledShareUris.toSet(),
            externalShareFinished, needsShareTarget)
        var next: String? = null
        admissionJournal.ifEditableOwner(owner) {
            next = ExternalShareSnapshot.save(this, state, admissionSession)
            true
        }
        if (next == null) toastShort(R.string.share_checkpoint_unavailable)
        else {
            externalCheckpoint?.takeUnless { it == next }?.let { ExternalShareSnapshot.discard(this, it) }
            externalCheckpoint = next
        }
        return next
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        if (refusedPrivateEditor) return
        if (!legacyExternalRecovery || !::binding.isInitialized) return
        // The old raw state was consumed by Android only once. It is now
        // private and remains fenced until an explicit safe disposition.
        for (input in listOf(binding.bodyInput, binding.recipientInput)) {
            input.isSaveEnabled = false
            input.isSaveFromParentEnabled = false
        }
        checkpointStandalone()
        holdAdmission(R.string.compose_admission_legacy_review)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        cameraCapture.save(outState)
        outState.putString(ADMISSION_SESSION, admissionSession)
        outState.putBoolean(ADMISSION_TRANSFERRED, transferredAdmissionDraft)
        outState.putBoolean(ADMISSION_DETACHED, detachedRegularDraft)
        outState.putBoolean(LEGACY_EXTERNAL_FENCE, legacyExternalFence)
        outState.putBoolean(LEGACY_EXTERNAL_PARTS_OK, legacyPartsComplete)
        val owner = admissionOwner
        if (admissionHeld && !legacyExternalFence) {
            // The original attempt token is assigned before any worker can be
            // launched. Even an unreadable journal cannot re-enable raw state.
            outState.putBoolean(ADMISSION_HELD, true)
            admissionToken?.let { outState.putString(ADMISSION_TOKEN, it) }
            if (owner?.kind == ComposeAdmissionJournal.Kind.FORWARD)
                outState.putString("forward_owner", owner.forwardOwner)
            if (owner?.kind == ComposeAdmissionJournal.Kind.DRAFT) {
                outState.putBoolean("uses_new_draft", true)
                outState.putLong("new_draft_generation", owner.generation)
            }
            for (input in listOf(binding.bodyInput, binding.recipientInput)) {
                input.isSaveEnabled = false
                input.isSaveFromParentEnabled = false
            }
            super.onSaveInstanceState(outState)
            return
        }
        regularEditorBaseline?.let { outState.putString(REGULAR_DRAFT_BASELINE, it.baselineHash()) }
        if (transferredAdmissionDraft && !admissionHeld && ::binding.isInitialized) {
            saveRegularDraft(showNow = false)
            regularEditorBaseline?.let { outState.putString(REGULAR_DRAFT_BASELINE, it.baselineHash()) }
            outState.putBoolean("uses_new_draft", true)
            newDraftGeneration?.let { outState.putLong("new_draft_generation", it) }
            super.onSaveInstanceState(outState)
            return
        }
        if (privateStandaloneEditor) {
            if (!draftDone && !isFinishing && ::binding.isInitialized) {
                if (externalShareJob?.isActive == true && !externalShareFinished) {
                    resumeSharedStaging = true
                    stagingJob?.cancel()
                    externalShareJob?.cancel()
                }
                val next = checkpointStandalone()
                if (next != null) outState.putString(ExternalShareSnapshot.BUNDLE_KEY, next)
                else {
                    val claimed = admissionOwner?.let { admissionJournal.lookup(it) } as? ComposeAdmissionJournal.Lookup.Found
                    claimed?.let { outState.putString(ADMISSION_TOKEN, it.entry.token) }
                }
            }
            super.onSaveInstanceState(outState)
            return
        }
        if (forwardToken != null) {
            checkpointForward()
            forwardOwner?.let { outState.putString("forward_owner", it) }
            super.onSaveInstanceState(outState)
            return
        }
        outState.putStringArrayList("handled_share_uris", ArrayList(handledShareUris))
        outState.putStringArrayList("recipients", ArrayList(recipients))
        outState.putString("attachments", DraftPrompt.encode(pendingAttachments))
        outState.putInt("group_mode", groupMode)
        outState.putBoolean("share_finished", externalShareFinished)
        outState.putBoolean("uses_new_draft", usesNewDraft)
        newDraftGeneration?.let { outState.putLong("new_draft_generation", it) }
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        if (regularDraftSaveFeedback.onResume(canShowRegularDraftFailure())) {
            toastShort(R.string.compose_regular_draft_save_failed)
        }
        if (!::binding.isInitialized) return
        if (!pickMode && binding.suggestionList.visibility == View.VISIBLE) binding.softkeyBar.root.visibility = View.GONE
        if (!admissionHeld && resumeSharedStaging && !externalShareFinished) {
            resumeSharedStaging = false
            handleIncomingIntent(restoreShare = true)
        }
    }

    override fun onPause() {
        cancelSuggestionFocus()
        holdToRecord.cancel()
        if (forwardToken == null) {
            if (privateStandaloneEditor && detachedRegularDraft && !draftDone && !admissionHeld &&
                ::binding.isInitialized && hasUnsent()) checkpointStandalone()
            if (!isChangingConfigurations && !privateStandaloneEditor) saveRegularDraft(showNow = false)
        } else checkpointForward()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            composeBackPress.interrupt()
            recipientPress = null
            suggestionEntry.clear()
            cancelSuggestionFocus()
            holdToRecord.cancel()
        }
    }

    private fun toastShort(resId: Int) {
        DsmsToast.makeText(this, resId, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun confirmRecipientInput() {
        if (pickMode) confirmTypedInPick()
        else if (binding.suggestionList.isShown && suggestionAdapter.itemCount > 0) {
            moveSuggestionFocus(0, binding.recipientInput)
        } else if (suggestionSearch?.isActive != true) addTypedRecipient()
    }

    private fun canSubmitToCommittedRecipients(): Boolean {
        if (admissionHeld || submitting || choosingNumber) return false
        if (!binding.recipientInput.text.isNullOrBlank()) {
            toastShort(R.string.confirm_recipient_before_sending)
            binding.recipientInput.requestFocus()
            return false
        }
        if (recipients.isEmpty()) {
            toastShort(R.string.no_recipients)
            return false
        }
        return true
    }

    private fun startScheduled() {
        if (!canSubmitToCommittedRecipients()) return
        val body = binding.bodyInput.text?.toString().orEmpty()
        if (body.isBlank()) { toastShort(R.string.schedule_needs_text); return }
        if (pendingAttachments.isNotEmpty() || stagingJob?.isActive == true) {
            toastShort(R.string.schedule_remove_attachments)
            return
        }
        ScheduleTimePicker.show(this) { at -> submit(at) }
    }

    private fun holdAdmission(status: Int) {
        admissionHeld = true
        submitting = true
        holdToRecord.cancel()
        cancelSuggestionFocus()
        admissionControls(false)
        binding.suggestionList.visibility = View.GONE
        binding.composeAdmissionStatus.setText(status)
        binding.composeAdmissionStatus.visibility = View.VISIBLE
        binding.composeAdmissionInspect.visibility =
            if (admissionDestination != null || legacyExternalFence) View.VISIBLE else View.GONE
        binding.composeAdmissionInspect.setText(if (legacyExternalFence)
            R.string.compose_legacy_keep_draft else R.string.compose_admission_inspect)
        updateComposeSoftkeys()
        binding.btnBack.requestFocus()
        toastShort(status)
    }

    private fun admissionControls(enabled: Boolean) {
        for (v in listOf(binding.bodyInput, binding.recipientInput, binding.btnGroupMode,
            binding.btnStart, binding.btnSchedule, binding.btnComposeAttach, binding.recipientChips,
            binding.attachChip, binding.suggestionList)) v.isEnabled = enabled
    }

    private fun releaseAdmission() {
        admissionHeld = false
        submitting = false
        admissionToken = null
        admissionDestination = null
        binding.composeAdmissionInspect.visibility = View.GONE
        admissionControls(true)
        binding.composeAdmissionStatus.visibility = View.GONE
        updateComposeSoftkeys()
        admissionObserver?.cancel()
        admissionObserver = null
    }

    private fun restoreAdmission(lookup: ComposeAdmissionJournal.Lookup, linksFollowed: Int = 0) {
        if (lookup == ComposeAdmissionJournal.Lookup.StaleCheckpoint && linksFollowed < 8) {
            val owner = admissionOwner
            val token = admissionToken
            if (owner != null && token != null) {
                val replacement = ExternalShareSnapshot.followRejected(this, owner, token)
                if (replacement != null && enterLinkedDetachedEditor(token)) {
                    // Follow the replacement's own receipt before exposing
                    // its editor; it may already have been submitted again.
                    val newOwner = checkNotNull(admissionOwner)
                    val next = admissionJournal.lookup(newOwner)
                    if (next == ComposeAdmissionJournal.Lookup.Editable &&
                        !ComposeAdmissionInProcess.running.value.containsKey(newOwner)) {
                        applyRejectedSnapshot(replacement.editor)
                    } else {
                        if (next == ComposeAdmissionJournal.Lookup.Editable) {
                            admissionToken = ComposeAdmissionInProcess.running.value[newOwner]
                            holdAdmission(R.string.compose_admission_pending)
                            observeAdmission(newOwner)
                        } else restoreAdmission(next, linksFollowed + 1)
                    }
                    return
                }
            }
        }
        // These fields may otherwise participate in framework restoration.
        for (input in listOf(binding.bodyInput, binding.recipientInput)) {
            input.isSaveEnabled = false
            input.isSaveFromParentEnabled = false
        }
        val entry = (lookup as? ComposeAdmissionJournal.Lookup.Found)?.entry
        if (entry == null) {
            holdAdmission(R.string.compose_admission_unknown)
            return
        }
        admissionToken = entry.token
        admissionDestination = entry.destination.takeIf { it > 0 } ?: entry.receipt?.conversation
        if (entry.state != ComposeAdmissionJournal.State.ACCEPTED) {
            admissionEditors.read(entry)?.let { state ->
                binding.bodyInput.setText(state.text)
                binding.recipientInput.setText(state.query)
                recipients.clear()
                recipients.addAll(state.recipients)
                pendingAttachments.clear()
                pendingAttachments.addAll(state.attachments)
                groupMode = state.mode
                updateRecipientLabel()
                updateAttachChip()
            }
        }
        val running = ComposeAdmissionInProcess.running.value[entry.owner] == entry.token
        holdAdmission(when {
            running -> R.string.compose_admission_pending
            entry.state == ComposeAdmissionJournal.State.ACCEPTED -> R.string.compose_admission_accepted
            entry.state == ComposeAdmissionJournal.State.REJECTED ||
                entry.state == ComposeAdmissionJournal.State.PREPARED -> R.string.compose_admission_draft_kept
            else -> R.string.compose_admission_unknown
        })
        observeAdmission(entry.owner)
    }

    private fun keepLegacyAdmissionDraft() {
        DsmsAlertBuilder(this).setMessage(R.string.compose_legacy_keep_warning)
            .setPositiveButton(R.string.compose_legacy_keep_draft) { _, _ ->
                if (saveExternalAsDraft() &&
                    ExternalShareSnapshot.retireResolved(applicationContext, admissionSession)) {
                    draftDone = true
                    finish()
                }
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun inspectAdmissionChat() {
        if (legacyExternalFence) {
            keepLegacyAdmissionDraft()
            return
        }
        val id = admissionDestination ?: return
        if (!admissionHeld) return
        lifecycleScope.launch {
            val chat = try { repo.db.conversations().byId(id) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
            if (chat == null || chat.hidden || !admissionHeld || admissionDestination != id) {
                toastShort(R.string.compose_admission_chat_unavailable)
                return@launch
            }
            // Do not finish, release the journal, transfer attachments, or place a send.
            ChatNavigation.open(this@ComposeActivity, ChatRoute(chat.id), inspect = true)
        }
    }

    private fun retirePrivateAdmissionOwner(owner: ComposeAdmissionJournal.Owner): Boolean = when (owner.kind) {
        ComposeAdmissionJournal.Kind.FORWARD ->
            ForwardHandoff.retireResolved(applicationContext, owner.checkpoint, owner.forwardOwner)
        ComposeAdmissionJournal.Kind.EXTERNAL ->
            privateStandaloneEditor && ExternalShareSnapshot.retireResolved(applicationContext, owner.checkpoint)
        ComposeAdmissionJournal.Kind.DRAFT, ComposeAdmissionJournal.Kind.THREAD -> false
    }

    private fun settleAcceptedAdmission(entry: ComposeAdmissionJournal.Entry): Boolean =
        ComposeAdmissionDisposition(admissionJournal).settle(entry, {
            if (entry.owner.kind == ComposeAdmissionJournal.Kind.DRAFT) {
                val snapshot = admissionEditors.read(entry) ?: return@settle false
                prefs.disposeAcceptedComposeDraft(NEW_DRAFT_ID, entry.owner.generation, entry.token, snapshot.text,
                    DraftPrompt.encode(snapshot.attachments), snapshot.recipients.distinct().joinToString("|"), snapshot.mode)
            } else retirePrivateAdmissionOwner(entry.owner)
        }, admissionEditors::discardSettled)

    private suspend fun transferRejectedAdmission(
        entry: ComposeAdmissionJournal.Entry,
    ): Pair<Long, ForwardHandoff.State>? {
        val prepared = withContext(Dispatchers.IO) {
            val snapshot = admissionEditors.readEditable(entry) ?: return@withContext null
            val draft = snapshot.asStoredDraft(0L)
            val generation = prefs.recoverRejectedComposeDraft(NEW_DRAFT_ID, entry.token, draft,
                entry.owner.generation.takeIf { entry.owner.kind == ComposeAdmissionJournal.Kind.DRAFT })
                ?: return@withContext null
            generation to snapshot
        } ?: return null
        val (generation, snapshot) = prepared
        if (!liveRegularEditors.attach(generation, admissionSession)) return null
        var adopted = false
        try {
            val transferred = withContext(Dispatchers.IO) {
                ComposeAdmissionDisposition(admissionJournal).settle(entry, {
                    entry.owner.kind == ComposeAdmissionJournal.Kind.DRAFT || retirePrivateAdmissionOwner(entry.owner)
                }, admissionEditors::discardSettled)
            }
            if (!transferred) return null
            regularEditorLease?.let { liveRegularEditors.detach(it, admissionSession) }
            regularEditorLease = generation
            regularEditorBaseline = snapshot.asStoredDraft(generation)
            adopted = true
            return generation to snapshot
        } finally {
            if (!adopted) liveRegularEditors.detach(generation, admissionSession)
        }
    }

    private fun Prefs.StoredDraft.baselineHash() = composeDraftBaselineHash(
        generation, text, attachments, start, end, recipients, recipientQuery, groupMode
    )

    private fun ForwardHandoff.State.asStoredDraft(generation: Long) = Prefs.StoredDraft(
        text, DraftPrompt.encode(attachments), start.coerceIn(0, text.length),
        end.coerceIn(0, text.length), generation, recipients.distinct().joinToString("|"), query, mode
    )

    private suspend fun thawRejectedAsDetached(entry: ComposeAdmissionJournal.Entry): Boolean {
        // The original opaque receipt is the rendezvous capability. A fresh
        // random token not yet in the old Bundle would be unreachable if this
        // Activity died after the old receipt was acknowledged.
        val nextSession = entry.token
        val snapshot = withContext(Dispatchers.IO) {
            if (entry.state != ComposeAdmissionJournal.State.REJECTED ||
                (admissionJournal.lookup(entry.owner, entry.token) as? ComposeAdmissionJournal.Lookup.Found)?.entry != entry)
                return@withContext null
            if (prefs.isRecoveredComposeDraft(NEW_DRAFT_ID, entry.token)) return@withContext null
            val stored = admissionEditors.readEditable(entry) ?: return@withContext null
            val state = ExternalShareSnapshot.State(stored, emptySet(), finished = true, needsTarget = false)
            if (!ExternalShareSnapshot.establishRejectedLink(applicationContext, entry.owner, nextSession, state))
                return@withContext null
            val transferred = ComposeAdmissionDisposition(admissionJournal).settle(entry, {
                if (entry.owner.kind == ComposeAdmissionJournal.Kind.DRAFT)
                    prefs.releaseRejectedComposePin(NEW_DRAFT_ID, entry.owner.generation, entry.token)
                else retirePrivateAdmissionOwner(entry.owner)
            }, admissionEditors::discardSettled)
            if (transferred) stored else null
        } ?: return false
        if (!enterLinkedDetachedEditor(nextSession)) return false
        applyRejectedSnapshot(snapshot)
        return true
    }

    private fun enterLinkedDetachedEditor(session: String): Boolean {
        if (!claimPrivateEditor(session)) return false
        regularEditorLease?.let { liveRegularEditors.detach(it, admissionSession) }
        regularEditorLease = null
        regularEditorBaseline = null
        forwardToken?.takeIf { forwardOwner != null }?.let { ForwardHandoff.close(this, it, forget = false) }
        forwardToken = null
        forwardOwner = null
        transferredAdmissionDraft = false
        detachedRegularDraft = true
        usesNewDraft = false
        newDraftGeneration = null
        admissionSession = session
        externalCheckpoint = session
        externalShareFinished = true
        needsShareTarget = false
        resumeSharedStaging = false
        handledShareUris.clear()
        admissionToken = null
        admissionOwner = ComposeAdmissionJournal.Owner(ComposeAdmissionJournal.Kind.EXTERNAL, checkpoint = session)
        admissionObserver?.cancel()
        admissionObserver = null
        return true
    }

    private fun thawTransferredDraft(generation: Long, snapshot: ForwardHandoff.State) {
        check(regularEditorLease == generation)
        val previous = forwardToken
        if (previous != null && forwardOwner != null) ForwardHandoff.close(this, previous, forget = false)
        forwardToken = null
        forwardOwner = null
        transferredAdmissionDraft = true
        usesNewDraft = true
        newDraftGeneration = generation
        admissionOwner = ComposeAdmissionJournal.Owner(ComposeAdmissionJournal.Kind.DRAFT, generation)
        releasePrivateEditor()
        applyRejectedSnapshot(snapshot)
    }

    private fun applyRejectedSnapshot(snapshot: ForwardHandoff.State) {
        binding.bodyInput.setText(snapshot.text)
        binding.bodyInput.setSelection(snapshot.start.coerceIn(0, snapshot.text.length),
            snapshot.end.coerceIn(0, snapshot.text.length))
        binding.recipientInput.setText(snapshot.query)
        recipients.clear()
        recipients.addAll(snapshot.recipients)
        pendingAttachments.clear()
        pendingAttachments.addAll(snapshot.attachments)
        groupMode = snapshot.mode
        for (input in listOf(binding.bodyInput, binding.recipientInput)) {
            input.isSaveEnabled = false
            input.isSaveFromParentEnabled = false
        }
        pickMode = false
        originalEditorLoaded = true
        updateRecipientLabel()
        updateAttachChip()
        releaseAdmission()
        binding.bodyInput.requestFocus()
        toastShort(R.string.compose_admission_draft_restored)
    }

    private fun observeAdmission(owner: ComposeAdmissionJournal.Owner) {
        if (admissionObserver?.isActive == true) return
        admissionObserver = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ComposeAdmissionInProcess.running.collect { active ->
                    if (owner in active || !admissionHeld || isFinishing) return@collect
                    val lookup = withContext(Dispatchers.IO) { admissionJournal.lookup(owner, admissionToken) }
                    val entry = (lookup as? ComposeAdmissionJournal.Lookup.Found)?.entry
                    when {
                        entry?.state == ComposeAdmissionJournal.State.ACCEPTED -> {
                            val settled = withContext(Dispatchers.IO) { settleAcceptedAdmission(entry) }
                            if (!settled) {
                                restoreAdmission(lookup)
                                return@collect
                            }
                            draftDone = true
                            pendingAttachments.clear()
                            repo.requestCompressionCleanup()
                            com.shomer.messages.util.ClipboardGuard.clearIfStillPasted(applicationContext)
                            val receipt = checkNotNull(entry.receipt)
                            // The receipt is already accepted; never retry
                            // the send merely because navigation was busy.
                            ChatNavigation.open(this@ComposeActivity, ChatRoute(receipt.conversation, atBox = true))
                            finish()
                        }
                        entry?.state == ComposeAdmissionJournal.State.REJECTED ||
                            entry?.state == ComposeAdmissionJournal.State.PREPARED -> {
                            val rejected = if (entry.state == ComposeAdmissionJournal.State.REJECTED) true
                            else withContext(Dispatchers.IO) { admissionJournal.rejectUnarmed(owner, entry.token) }
                            val stableRejection = entry.copy(state = ComposeAdmissionJournal.State.REJECTED)
                            val linked = rejected && withContext(Dispatchers.IO) {
                                ExternalShareSnapshot.hasRejectedLinkCandidate(applicationContext, entry.token)
                            }
                            val transferred = if (rejected && !linked) transferRejectedAdmission(stableRejection)
                                else null
                            if (transferred != null) thawTransferredDraft(transferred.first, transferred.second)
                            else if (!rejected || !thawRejectedAsDetached(stableRejection)) {
                                restoreAdmission(lookup)
                                if (rejected) toastShort(R.string.compose_rejected_storage_held)
                            }
                        }
                        lookup == ComposeAdmissionJournal.Lookup.Editable && originalEditorLoaded -> {
                            releaseAdmission()
                            toastShort(R.string.delivery_failed_plain)
                        }
                        else -> restoreAdmission(lookup)
                    }
                }
            }
        }
    }

    private fun startComposeAdmission(owner: ComposeAdmissionJournal.Owner, conversation: Long,
                                      mode: Int?, sendAt: Long?, editor: ForwardHandoff.State) {
        if (!ownsPrivateEditor(owner)) {
            toastShort(R.string.share_checkpoint_unavailable)
            return
        }
        val token = ForwardHandoff.newToken()
        val regularGeneration = owner.generation.takeIf { owner.kind == ComposeAdmissionJournal.Kind.DRAFT }
        val baseline = regularEditorBaseline
        val session = admissionSession
        val regularLeaseHeld = regularGeneration != null &&
            baseline?.generation == regularGeneration && liveRegularEditors.retain(regularGeneration, session)
        if (regularGeneration != null && !regularLeaseHeld) {
            toastShort(R.string.share_checkpoint_unavailable)
            return
        }
        if (!ComposeAdmissionInProcess.start(owner, token)) {
            if (regularLeaseHeld) liveRegularEditors.detach(checkNotNull(regularGeneration), session)
            admissionToken = ComposeAdmissionInProcess.running.value[owner]
            holdAdmission(R.string.compose_admission_pending)
            observeAdmission(owner)
            return
        }
        val store = admissionJournal
        val editors = admissionEditors
        // A bounded, exact private checkpoint precedes both the opaque held
        // state and departure from the Activity. There is no send on failure.
        if (runCatching { editors.prepare(owner, token, conversation, editor) }.getOrNull() == null) {
            ComposeAdmissionInProcess.finish(owner, token)
            if (regularLeaseHeld) liveRegularEditors.detach(checkNotNull(regularGeneration), session)
            if (store.lookup(owner) != ComposeAdmissionJournal.Lookup.Editable) {
                admissionToken = token
                holdAdmission(R.string.compose_admission_unknown)
            } else toastShort(R.string.share_checkpoint_unavailable)
            return
        }
        admissionToken = token
        holdAdmission(R.string.compose_admission_pending)
        observeAdmission(owner)
        val draftPrefs = prefs
        val pinned = regularGeneration?.let { editor.asStoredDraft(it) }
        val queue = repo
        queue.scope.launch(Dispatchers.IO) {
            if (pinned != null &&
                !draftPrefs.pinComposeDraft(NEW_DRAFT_ID, checkNotNull(baseline), token, pinned)) {
                store.rejectUnarmed(owner, token)
                return@launch
            }
            ComposeCarrierAdmission(store).submit(owner, token, conversation) { evidence ->
                queue.queueComposeAdmission(conversation, editor.text, editor.attachments, mode, sendAt, evidence)
            }
        }.invokeOnCompletion {
            if (regularLeaseHeld) liveRegularEditors.detach(checkNotNull(regularGeneration), session)
            ComposeAdmissionInProcess.finish(owner, token)
        }
    }

    private fun start() = submit(null)

    private fun submit(scheduleAt: Long?) {
        if (!canSubmitToCommittedRecipients()) return
        submitting = true
        val addresses = recipients.toList()
        val mode = groupMode
        val body = binding.bodyInput.text?.toString().orEmpty()
        binding.bodyInput.isEnabled = false
        binding.recipientInput.isEnabled = false
        lifecycleScope.launch {
            try {
                stagingJob?.join()
                val attachments = pendingAttachments.toList()
                val hasPayload = body.isNotBlank() || attachments.isNotEmpty()
                val convo = repo.getOrCreateConversation(addresses)
                val overrideMode = mode.takeIf { convo.isGroup }
                if (hasPayload || scheduleAt != null) {
                    val owner = admissionOwner
                    if (owner == null) {
                        toastShort(R.string.share_checkpoint_unavailable)
                        return@launch
                    }
                    startComposeAdmission(owner, convo.id, overrideMode, scheduleAt, ForwardHandoff.State(
                        body, attachments, addresses, "", mode,
                        binding.bodyInput.selectionStart, binding.bodyInput.selectionEnd))
                    return@launch
                }
                // A recipient-only composer opens the conversation without authorizing a write.
                if (ChatNavigation.open(this@ComposeActivity, ChatRoute(convo.id, atBox = true))) finish()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toastShort(R.string.delivery_failed_plain)
            } finally {
                if (!admissionHeld) {
                    submitting = false
                    binding.bodyInput.isEnabled = true
                    binding.recipientInput.isEnabled = true
                }
            }
        }
    }

    class SuggestionAdapter(
        private val onPick: (ContactsHelper.Contact) -> Unit
    ) : RecyclerView.Adapter<SuggestionAdapter.VH>() {

        private var items: List<ContactsHelper.Contact> = emptyList()

        fun submit(list: List<ContactsHelper.Contact>) {
            items = list
            notifyDataSetChanged()
        }

        fun itemAt(i: Int): ContactsHelper.Contact? = items.getOrNull(i)

        class VH(val b: ItemSuggestionBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val b = ItemSuggestionBinding.inflate(
                android.view.LayoutInflater.from(parent.context), parent, false
            )
            b.root.isFocusable = true
            b.root.background = ThemeUtils.focusFill(parent.context)
            b.root.foreground = ThemeUtils.focusStroke(parent.context)
            return VH(b)
        }

        override fun getItemCount(): Int = items.size

        var hlQuery = ""
        var hlDigits = ""
        var hlT9 = true

        override fun onBindViewHolder(holder: VH, position: Int) {
            val c = items[position]
            HL_COLOR = ThemeUtils.accentColor(holder.itemView.context)
            holder.b.suggestionName.text =
                highlightName(c.name, hlQuery, if (hlT9) hlDigits else "")
            holder.b.suggestionNumber.text = highlightNumber(c.number, hlDigits)
            holder.itemView.setOnClickListener {
                if (items.getOrNull(holder.bindingAdapterPosition) == c) onPick(c)
            }
        }
    }
}

// ---------- suggestion matching helpers ----------

private val wordSplit = Regex("[\\s,.\\-]+")

/** Keypad T9 digits for a name, char-aligned with the input string. */
private fun t9Of(t: String): String = t.lowercase().map { ch ->
    when (ch) {
        in 'a'..'c' -> '2'; in 'd'..'f' -> '3'; in 'g'..'i' -> '4'
        in 'j'..'l' -> '5'; in 'm'..'o' -> '6'; in 'p'..'s' -> '7'
        in 't'..'v' -> '8'; in 'w'..'z' -> '9'; else -> ch
    }
}.joinToString("")

/** match highlight = the user's current accent (set on each bind) */
private var HL_COLOR = 0xFF3D74FF.toInt()

/** Bold + color the matched stretch (letters or T9 digits) inside a name. */
private fun highlightName(name: String, q: String, digits: String): CharSequence {
    var start = -1
    var len = 0
    if (q.isNotBlank()) {
        val i = name.lowercase().indexOf(q)
        if (i >= 0) { start = i; len = q.length }
    }
    if (start < 0 && digits.length >= 2) {
        // t9Of is char-aligned, so an index there is an index in the name
        val i = t9Of(name).indexOf(digits)
        if (i >= 0) { start = i; len = digits.length }
    }
    if (start < 0) return name
    return android.text.SpannableString(name).apply {
        setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
            start, start + len, 0)
        setSpan(android.text.style.ForegroundColorSpan(HL_COLOR), start, start + len, 0)
    }
}

/** Highlight the typed digits inside a possibly formatted number. */
private fun highlightNumber(number: String, digits: String): CharSequence {
    if (digits.length < 2) return number
    val raw = StringBuilder()
    val idx = ArrayList<Int>()
    number.forEachIndexed { i, ch -> if (ch.isDigit()) { raw.append(ch); idx.add(i) } }
    val pos = raw.indexOf(digits)
    if (pos < 0 || pos + digits.length > idx.size) return number
    val s2 = idx[pos]
    val e2 = idx[pos + digits.length - 1] + 1
    return android.text.SpannableString(number).apply {
        setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), s2, e2, 0)
        setSpan(android.text.style.ForegroundColorSpan(HL_COLOR), s2, e2, 0)
    }
}

/** prefs key id of the New message draft that has no recipient yet */
internal const val NEW_DRAFT_ID = -77L

internal const val EXTRA_PUBLIC_ENTRY = "public_compose_entry"

/** Only the Android share/send contract crosses into the private composer. */
class ExternalComposeActivity : android.app.Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (com.shomer.messages.util.UserStorage.isUnlocked(this) && savedInstanceState == null) runCatching {
            val incoming = intent
            val next = Intent(this, ComposeActivity::class.java).putExtra(EXTRA_PUBLIC_ENTRY, true)
            when (val action = incoming.action) {
                Intent.ACTION_SENDTO, Intent.ACTION_VIEW -> {
                    val data = incoming.data ?: return@runCatching
                    if (data.scheme?.lowercase() !in setOf("sms", "smsto", "mms", "mmsto")) return@runCatching
                    next.action = action
                    next.data = data
                }
                Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                    next.action = action
                    next.type = incoming.type
                    @Suppress("DEPRECATION")
                    val streams = if (action == Intent.ACTION_SEND) {
                        mutableListOf<Uri>().apply { (incoming.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)?.let(::add) }
                    } else {
                        @Suppress("DEPRECATION")
                        incoming.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.take(64)?.toMutableList() ?: mutableListOf()
                    }
                    incoming.clipData?.let { clip ->
                        for (i in 0 until minOf(clip.itemCount, 64)) clip.getItemAt(i).uri?.let { streams.add(it) }
                    }
                    val allowed = streams.asSequence().filter {
                        it.scheme == "content" && it.authority?.startsWith(packageName) != true &&
                            checkUriPermission(it, android.os.Process.myPid(), android.os.Process.myUid(),
                                Intent.FLAG_GRANT_READ_URI_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    }.distinct().take(64).toList()
                    if (allowed.isNotEmpty()) {
                        if (allowed.size == 1 && action == Intent.ACTION_SEND) {
                            next.putExtra(Intent.EXTRA_STREAM, allowed.first())
                        } else {
                            next.action = Intent.ACTION_SEND_MULTIPLE
                            next.putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(allowed))
                        }
                        if (incoming.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) {
                            next.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            next.clipData = android.content.ClipData.newRawUri("Attachment", allowed.first()).apply {
                                allowed.drop(1).forEach { addItem(android.content.ClipData.Item(it)) }
                            }
                        }
                    }
                }
                else -> return@runCatching
            }
            incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.take(128 * 1024)?.let {
                next.putExtra(Intent.EXTRA_TEXT, it)
            }
            // Alone in its own task (see the manifest): the message goes to Messages' own. Each one is marked as
            // different, else Android takes a second message to the same number for the one that began the task
            // and only shows what is open there.
            if (isTaskRoot && android.os.Build.VERSION.SDK_INT >= 29) {
                next.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).identifier = java.util.UUID.randomUUID().toString()
            }
            startActivity(next)
            overridePendingTransition(0, 0)
        }
        finish()
    }
}
