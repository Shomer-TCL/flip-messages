package com.shomer.messages.ui.settings

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.lifecycle.lifecycleScope
import com.shomer.messages.R
import com.shomer.messages.data.ConversationEntity
import com.shomer.messages.data.NotesChat
import com.shomer.messages.ui.ChatFilterPassword
import com.shomer.messages.ui.DsmsAlertBuilder
import com.shomer.messages.ui.NumberListPicker
import com.shomer.messages.ui.ThreadActivity
import com.shomer.messages.util.ChatFilter
import com.shomer.messages.util.Prefs
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The whitelist / blacklist screens: nothing is read or drawn before the password. It counts for
 * these screens together and only while one of them is on the screen: leaving the app, another
 * screen or the screen going off closes them, and the next opening asks again.
 */
abstract class LockedListActivity : SimpleListActivity() {

    companion object {
        private val shown = HashSet<LockedListActivity>()
        private val open = HashSet<LockedListActivity>()
        private var unlocked = false
    }

    private var asking = false
    /** A chat opened from here: this screen stays under it, locked. */
    protected var openingChat = false

    abstract fun loadUnlocked()

    /** Protected operations and late callbacks must belong to a live unlocked screen. */
    protected fun hasUnlockedScreen(): Boolean =
        unlocked && this in shown && !isFinishing && !isDestroyed

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        open += this
        binding.root.visibility = View.INVISIBLE
    }

    override fun onStart() {
        super.onStart()
        shown += this
        openingChat = false
    }

    final override fun load() {
        if (isFinishing || this !in shown) return
        if (hasUnlockedScreen()) {
            binding.root.visibility = View.VISIBLE
            loadUnlocked()
        } else if (!asking) {
            asking = true
            ChatFilterPassword.ask(this, onCancel = { finish() }) {
                asking = false
                if (isFinishing || isDestroyed || this !in shown) return@ask
                unlocked = true
                load()
            }
        }
    }

    /** A change that is finished even when this screen closes meanwhile. */
    protected fun edit(change: suspend () -> Unit) {
        lifecycleScope.launch { withContext(NonCancellable) { change() }; load() }
    }

    override fun onStop() {
        shown -= this
        asking = false
        if (shown.isEmpty() && !isChangingConfigurations) {
            unlocked = false
            for (screen in open.toList()) {
                screen.binding.root.visibility = View.INVISIBLE
                if (!openingChat) screen.finish()
            }
        }
        super.onStop()
    }

    override fun onDestroy() {
        open -= this
        super.onDestroy()
    }
}

/** Whitelist / blacklist of chats: mode, the two lists, the switches and what was left out. */
class ChatFilterActivity : LockedListActivity() {

    private enum class Row { MODE, WHITELIST, BLACKLIST, KEYWORDS, CODES, CONTACTS, FILTERED, PASSWORD }

    private val adapter = RowAdapter<Row>(::open)

    override fun titleRes(): Int = R.string.cf_title

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding.list.adapter = adapter
    }

    override fun loadUnlocked() {
        lifecycleScope.launch {
            val left = repo.db.conversations().filteredList().size
            val mode = prefs.chatFilterMode
            fun onOff(on: Boolean, detail: Int) = getString(if (on) R.string.cf_on else R.string.cf_off_switch) +
                " \u00B7 " + getString(detail)
            val rows = ArrayList<BoundSettingsRow<Row>>()
            rows += BoundSettingsRow(Row.MODE, getString(R.string.cf_mode),
                if (mode == ChatFilter.WHITELIST) getString(R.string.cf_mode_whitelist_sub) else getString(modeLabel(mode)))
            rows += BoundSettingsRow(Row.WHITELIST, getString(R.string.cf_whitelist), chats(prefs.chatWhitelist.size))
            rows += BoundSettingsRow(Row.BLACKLIST, getString(R.string.cf_blacklist), chats(prefs.chatBlacklist.size))
            rows += BoundSettingsRow(Row.KEYWORDS, getString(R.string.keywords_title), getString(R.string.cf_keywords_sub))
            if (mode == ChatFilter.WHITELIST) {
                rows += BoundSettingsRow(Row.CODES, getString(R.string.cf_codes),
                    onOff(prefs.chatFilterCodes, R.string.cf_codes_sub))
                rows += BoundSettingsRow(Row.CONTACTS, getString(R.string.cf_contacts),
                    onOff(prefs.chatFilterContacts, R.string.cf_contacts_sub))
            }
            // Off the whitelist means out of sight altogether, so there is no word of those chats here.
            if (mode == ChatFilter.BLACKLIST) rows += BoundSettingsRow(Row.FILTERED, getString(R.string.cf_filtered), chats(left))
            rows += BoundSettingsRow(Row.PASSWORD, getString(R.string.cf_pw_change), getString(R.string.cf_pw_change_sub))
            submitKeepingFocus(rows)
        }
    }

    private fun submitKeepingFocus(rows: List<BoundSettingsRow<Row>>) {
        val at = binding.list.focusedChild?.let { binding.list.getChildAdapterPosition(it) } ?: 0
        adapter.submit(rows)
        binding.list.post {
            binding.list.findViewHolderForAdapterPosition(at.coerceIn(0, rows.lastIndex))?.itemView?.requestFocus()
        }
    }

    private fun chats(n: Int) = resources.getQuantityString(R.plurals.cf_chats, n, n)

    private fun modeLabel(mode: String) = when (mode) {
        ChatFilter.WHITELIST -> R.string.cf_mode_whitelist
        ChatFilter.BLACKLIST -> R.string.cf_mode_blacklist
        else -> R.string.cf_mode_off
    }

    private fun open(row: Row) {
        if (!hasUnlockedScreen()) return
        when (row) {
            Row.MODE -> pickMode()
            Row.WHITELIST, Row.BLACKLIST -> startActivity(Intent(this, ChatFilterListActivity::class.java)
                .putExtra(ChatFilterListActivity.EXTRA_WHITELIST, row == Row.WHITELIST))
            Row.KEYWORDS -> startActivity(Intent(this, KeywordsActivity::class.java))
            Row.CODES -> edit { repo.toggleChatFilterCodes() }
            Row.CONTACTS -> edit { repo.toggleChatFilterContacts() }
            Row.FILTERED -> startActivity(Intent(this, FilteredChatsActivity::class.java))
            Row.PASSWORD -> ChatFilterPassword.change(this) {
                android.widget.Toast.makeText(this, R.string.cf_pw_changed, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun pickMode() {
        val modes = listOf(ChatFilter.OFF, ChatFilter.WHITELIST, ChatFilter.BLACKLIST)
        DsmsAlertBuilder(this)
            .setTitle(R.string.cf_mode)
            .setSingleChoiceItems(modes.map { getString(modeLabel(it)) }.toTypedArray(),
                modes.indexOf(prefs.chatFilterMode)) { d, w ->
                d.dismiss()
                if (modes[w] == ChatFilter.WHITELIST && prefs.chatWhitelist.isEmpty()) startWhitelist()
                else setMode(modes[w])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun setMode(mode: String) {
        edit { repo.setChatFilterMode(mode) }
    }

    /** An empty whitelist would take every chat away at once, so that is asked first. */
    private fun startWhitelist() {
        DsmsAlertBuilder(this)
            .setTitle(R.string.cf_start_title)
            .setItems(arrayOf(getString(R.string.cf_start_all), getString(R.string.cf_start_empty))) { _, w ->
                edit {
                    if (w == 0) {
                        val now = NotesChat.filterOff(this@ChatFilterActivity, repo.db.conversations().visible())
                            .filterNot { NotesChat.isNotes(it) }
                        repo.changeChatList(true, now.map { it.addresses }, add = true)
                    }
                    repo.setChatFilterMode(ChatFilter.WHITELIST)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}

/** One of the two lists. OK on a row offers to remove it; the button adds. */
class ChatFilterListActivity : LockedListActivity() {

    companion object { const val EXTRA_WHITELIST = "whitelist" }

    private val whitelist by lazy { intent.getBooleanExtra(EXTRA_WHITELIST, true) }
    private val adapter = RowAdapter<String>(::entryOptions)

    override fun titleRes(): Int = if (whitelist) R.string.cf_whitelist else R.string.cf_blacklist

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding.list.adapter = adapter
        // With the whitelist on, a pick list of the other chats would show what must not show.
        binding.btnAction.visibility = if (whitelist && prefs.chatFilterMode == ChatFilter.WHITELIST) View.GONE else View.VISIBLE
        binding.btnAction.setText(R.string.cf_add_chats)
        binding.btnAction.setOnClickListener { addFromChats() }
        binding.btnAction2.visibility = View.VISIBLE
        binding.btnAction2.setText(R.string.cf_add_number)
        binding.btnAction2.setOnClickListener {
            NumberListPicker.show(this, titleRes(), emptyList()) { numbers -> add(numbers) }
        }
    }

    private suspend fun allChats(): List<ConversationEntity> =
        repo.db.conversations().all().filterNot { NotesChat.isNotes(it) || it.hidden }
            .let { all -> val out = repo.db.conversations().walledOffIds().toHashSet(); all.filterNot { it.id in out } }

    override fun loadUnlocked() {
        lifecycleScope.launch {
            val list = with(Prefs.get(this@ChatFilterListActivity)) { if (whitelist) chatWhitelist else chatBlacklist }
            val named = allChats().associateBy { ChatFilter.key(it.addresses, com.shomer.messages.util.PhoneUtils::normalize) }
            val rows = list.map { entry ->
                val chat = named[ChatFilter.key(entry, com.shomer.messages.util.PhoneUtils::normalize)]
                val shown = entry.replace("|", ", ")
                val title = chat?.displayTitle()
                    ?: com.shomer.messages.util.ContactsHelper.lookupName(this@ChatFilterListActivity, entry) ?: shown
                BoundSettingsRow(entry, title, if (title == shown) "" else shown)
            }.sortedBy { it.title.lowercase() }
            adapter.submit(rows)
            setEmpty(rows.isEmpty())
        }
    }

    private fun add(entries: Collection<String>) {
        if (entries.isEmpty()) return
        edit { repo.changeChatList(whitelist, entries, add = true) }
    }

    private fun addFromChats() {
        lifecycleScope.launch {
            val chats = allChats().filterNot { repo.isOnChatList(whitelist, it) }.sortedByDescending { it.snippetDate }
            if (chats.isEmpty()) {
                DsmsAlertBuilder(this@ChatFilterListActivity).setMessage(R.string.cf_none_left)
                    .setPositiveButton(android.R.string.ok, null).show()
                return@launch
            }
            val picked = BooleanArray(chats.size)
            DsmsAlertBuilder(this@ChatFilterListActivity)
                .setTitle(R.string.cf_add_chats)
                .setMultiChoiceItems(chats.map { it.displayTitle() }.toTypedArray(), picked) { _, i, on -> picked[i] = on }
                .setPositiveButton(R.string.add) { _, _ -> add(chats.filterIndexed { i, _ -> picked[i] }.map { it.addresses }) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun entryOptions(entry: String) {
        DsmsAlertBuilder(this)
            .setItems(arrayOf(getString(if (whitelist) R.string.cf_remove_white else R.string.cf_remove_black))) { _, _ ->
                fun remove() = edit { repo.changeChatList(whitelist, listOf(entry), add = false) }
                if (whitelist && prefs.chatFilterMode == ChatFilter.WHITELIST && prefs.chatFilterContacts) {
                    DsmsAlertBuilder(this).setMessage(R.string.cf_leave_white_contacts_confirm)
                        .setPositiveButton(R.string.remove) { _, _ -> remove() }
                        .setNegativeButton(android.R.string.cancel, null).show()
                } else remove()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}

/** Everything the blacklist left out, whole and readable. The whitelist shows nothing here. */
class FilteredChatsActivity : LockedListActivity() {

    private val adapter = RowAdapter<ConversationEntity>(::rowOptions)

    override fun titleRes(): Int = R.string.cf_filtered

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding.list.adapter = adapter
    }

    override fun onStart() {
        super.onStart()
        if (prefs.chatFilterMode != ChatFilter.BLACKLIST) finish()
    }

    override fun loadUnlocked() {
        if (prefs.chatFilterMode != ChatFilter.BLACKLIST) { finish(); return }
        lifecycleScope.launch {
            val items = repo.db.conversations().filteredList()
            adapter.submit(items.map {
                val title = if (it.unreadCount > 0) "(${it.unreadCount}) ${it.displayTitle()}" else it.displayTitle()
                BoundSettingsRow(it, title, it.snippet.take(80))
            })
            setEmpty(items.isEmpty())
        }
    }

    private fun rowOptions(c: ConversationEntity) {
        DsmsAlertBuilder(this)
            .setTitle(c.displayTitle())
            .setItems(arrayOf(getString(R.string.open), getString(R.string.cf_remove_black))) { _, w ->
                if (w == 0) {
                    openingChat = true
                    startActivity(Intent(this, ThreadActivity::class.java)
                        .putExtra(ThreadActivity.EXTRA_CONVO_ID, c.id)
                        .putExtra(com.shomer.messages.ui.FilteredThreadAccess.EXTRA,
                            com.shomer.messages.ui.FilteredThreadAccess.issue(c.id)))
                } else edit { repo.changeChatList(false, listOf(c.addresses), add = false) }
            }
            .show()
    }
}
