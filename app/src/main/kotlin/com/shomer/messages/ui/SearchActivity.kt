package com.shomer.messages.ui

import android.content.Intent
import android.os.Bundle
import android.text.InputFilter
import android.view.WindowManager
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.View
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.room.invalidationTrackerFlow
import androidx.room.withTransaction
import androidx.recyclerview.widget.RecyclerView
import com.shomer.messages.R
import com.shomer.messages.data.NotesChat
import com.shomer.messages.data.Repo
import com.shomer.messages.data.SearchRow
import com.shomer.messages.databinding.ActivitySearchBinding
import com.shomer.messages.databinding.ItemSuggestionBinding
import com.shomer.messages.util.Formatters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class SearchActivity : BaseActivity() {
    companion object { internal const val EXTRA_HIDDEN_ONLY = "search_hidden_only" }

    private val hiddenOnly by lazy { intent.getBooleanExtra(EXTRA_HIDDEN_ONLY, false) }

    private lateinit var binding: ActivitySearchBinding
    private lateinit var repo: Repo
    private lateinit var adapter: ResultAdapter
    private var searchJob: Job? = null
    private var debouncing = false
    private var openJob: Job? = null
    private val requests = UiRequestGate()
    private var lastSubmittedQuery: String? = null
    private var hasStopped = false
    private val resultFocus = SearchResultFocus()
    private var renderedSearch = false
    private val searchPrefs get() = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
    private val notesListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "notes_chat") refreshVisibleResults()
    }

    private fun focusedResultId(): Long? = binding.resultList.focusedChild
        ?.let(binding.resultList::getChildViewHolder)?.itemId?.takeUnless { it == RecyclerView.NO_ID }

    private fun refreshVisibleResults() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val term = lastSubmittedQuery ?: return
        // A pending debounce has not read the database yet. Let it retain
        // its original deadline; a running/completed query must be refreshed.
        if (debouncing) return
        focusedResultId()?.let(resultFocus::restore)
        run(term, keepRestore = true)
    }

    private fun restoreResultFocusIfReady() {
        if (!hasWindowFocus() || !renderedSearch) return
        val list = binding.resultList
        val origin = currentFocus
        val ticket = resultFocus.acquire(adapter.idAt(0), binding.searchInput.hasFocus()) {
            adapter.positionOf(it) >= 0
        } ?: return
        list.scrollToPosition(adapter.positionOf(ticket.id))
        fun retry(count: Int) {
            if (!resultFocus.isCurrent(ticket)) return
            val focus = currentFocus
            val view = list.findViewHolderForItemId(ticket.id)?.itemView
            if (!hasWindowFocus() || !list.isAttachedToWindow || !renderedSearch ||
                (focus != null && focus !== origin && !list.hasFocus())) {
                // A different control took focus before the RecyclerView finished laying out.
                resultFocus.complete(ticket)
                return
            }
            if (view != null && (view.hasFocus() || view.requestFocus())) {
                resultFocus.complete(ticket)
            } else if (count > 0) list.postOnAnimation { retry(count - 1) }
            else resultFocus.complete(ticket)
        }
        list.postOnAnimation { retry(4) }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!::binding.isInitialized) return
        if (hasFocus) {
            restoreResultFocusIfReady()
        } else {
            cancelPendingOpen()
            resultFocus.pause()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::binding.isInitialized && event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount == 0) cancelPendingOpen()
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && binding.searchInput.hasFocus() &&
                (searchJob?.isActive == true || adapter.itemCount > 0)) {
                resultFocus.enterResults()
                restoreResultFocusIfReady()
                return true
            }
            resultFocus.clear()
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            cancelPendingOpen()
            resultFocus.clear()
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (hiddenOnly) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        binding = ActivitySearchBinding.inflate(layoutInflater)
        binding.searchInput.filters = binding.searchInput.filters + InputFilter { source, start, end, dest, dstart, dend ->
            if (dest.length.toLong() - (dend - dstart) + (end - start) > SearchScope.MAX_QUERY_CHARS &&
                end > start) {
                DsmsToast.makeText(this, searchLimitMessage(), android.widget.Toast.LENGTH_SHORT).show()
                dest.subSequence(dstart, dend)
            } else null
        }
        setContentView(binding.root)
        if (hiddenOnly) binding.searchInput.setHint(R.string.search_hidden_chats)
        repo = Repo.get(this)

        adapter = ResultAdapter { open(it) }
        binding.resultList.layoutManager = SteadyLinearLayoutManager(this)
        binding.resultList.adapter = adapter
        // Do not let change/removal animation retain previously visible message text.
        binding.resultList.itemAnimator = null
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                repo.db.invalidationTrackerFlow("conversations", "messages").collect { refreshVisibleResults() }
            }
        }

        binding.btnBack.setOnClickListener { finish() }
        binding.btnSearchGo.setOnClickListener {
            run(binding.searchInput.text?.toString().orEmpty())
        }
        binding.searchInput.setOnEditorActionListener { v, _, _ ->
            run(v.text?.toString().orEmpty())
            true
        }

        softkeys = Softkeys(this, binding.softkeyBar).also {
            it.set(
                getString(R.string.back), null, getString(R.string.menu_search),
                onLeft = { finish() },
                onRight = { run(binding.searchInput.text?.toString().orEmpty()) }
            )
        }

        ThemeUtils.applyFocusHighlightRound(binding.btnBack, binding.btnSearchGo)
        ThemeUtils.applyFocusHighlight(binding.searchInput)

        binding.searchInput.doAfterTextChanged {
            val text = it?.toString().orEmpty()
            if (text.trim() != lastSubmittedQuery) run(text, live = true)
        }

        if (savedInstanceState == null) {
            val initial = intent.getStringExtra("query").orEmpty()
            if (initial.isNotBlank()) {
                if (initial.length <= SearchScope.MAX_QUERY_CHARS) binding.searchInput.setText(initial)
                run(initial)
            } else {
                binding.searchInput.requestFocus()
            }
        }
    }

    private fun clearResults(keepRestore: Boolean = false) {
        if (keepRestore) resultFocus.rerender() else resultFocus.clear()
        renderedSearch = false
        requests.invalidate()
        searchJob?.cancel()
        openJob?.cancel()
        debouncing = false
        lastSubmittedQuery = null
        binding.emptyLabel.visibility = View.GONE
        binding.resultList.visibility = View.INVISIBLE
        adapter.submit(emptyList(), emptyMap(), "")
    }

    private fun searchLimitMessage(): String =
        getString(R.string.search_query_limit, SearchScope.MAX_QUERY_CHARS, SearchScope.MAX_QUERY_TERMS)

    private fun run(query: String, keepRestore: Boolean = false, live: Boolean = false) {
        clearResults(keepRestore)
        val fts = SearchScope.prefixQuery(query)
        if (fts == null) {
            binding.emptyLabel.text = searchLimitMessage()
            binding.emptyLabel.visibility = View.VISIBLE
            return
        }
        val term = query.trim()
        if (term.isEmpty()) return
        lastSubmittedQuery = term
        binding.emptyLabel.setText(R.string.messages_searching)
        binding.emptyLabel.visibility = View.VISIBLE
        val generation = requests.next()
        debouncing = live
        searchJob = lifecycleScope.launch {
            try {
                if (live) delay(SearchScope.LIVE_DEBOUNCE_MS)
                if (!requests.isCurrent(generation)) return@launch
                if (!com.shomer.messages.data.DatabaseRecovery.ready(this@SearchActivity)) {
                    debouncing = false
                    if (requests.isCurrent(generation)) binding.emptyLabel.setText(R.string.messages_search_retry)
                    return@launch
                }
                if (!requests.isCurrent(generation)) return@launch
                debouncing = false
                val notesEnabled = NotesChat.enabled(this@SearchActivity)
                val (combined, titles) = repo.db.withTransaction {
                    val conversations = repo.db.conversations()
                    val messages = repo.db.messages()
                    val normal = if (fts.isBlank()) emptyList() else repo.db.messages().search(
                        fts, hiddenOnly, notesEnabled, NotesChat.KEY)
                    val codes = messages.searchCodes(term, hiddenOnly, notesEnabled, NotesChat.KEY)
                    val body = (normal + codes).sortedWith(compareByDescending<SearchRow> { it.date }
                        .thenByDescending { it.id }).take(SearchScope.BODY_RESULT_LIMIT)
                    val titles = LinkedHashMap<Long, String>()
                    val convoRows = ArrayList<SearchRow>()
                    // The SQL predicate removes most irrelevant title candidates.
                    // The exact comparison (including Unicode) is performed in
                    // bounded pages, never on full ConversationEntity snapshots.
                    var before = Long.MAX_VALUE
                    val coarse = SearchScope.coarseTitleQuery(term)
                    while (convoRows.size < SearchScope.TITLE_RESULT_LIMIT) {
                        ensureActive()
                        val page = conversations.searchTitlePage(before, hiddenOnly, notesEnabled,
                            NotesChat.KEY, coarse, SearchScope.TITLE_PAGE_SIZE)
                        if (page.isEmpty()) break
                        val matching = page.filter { it.matches(term) }
                        if (matching.isNotEmpty()) {
                            val previews = messages.searchTitlePreviews(matching.map { it.id },
                                hiddenOnly, notesEnabled, NotesChat.KEY)
                                .take(SearchScope.TITLE_RESULT_LIMIT - convoRows.size)
                            val wanted = previews.mapTo(HashSet()) { it.convoId }
                            matching.filter { it.id in wanted }.forEach { titles[it.id] = it.resultTitle(term) }
                            convoRows.addAll(previews)
                        }
                        if (page.size < SearchScope.TITLE_PAGE_SIZE) break
                        before = page.last().id
                    }
                    val missing = body.map { it.convoId }.distinct().filterNot(titles::containsKey)
                    if (missing.isNotEmpty()) conversations.searchTitlesByIds(missing, hiddenOnly,
                        notesEnabled, NotesChat.KEY).forEach { titles[it.id] = it.resultTitle(term) }
                    SearchScope.visibleHits(convoRows + body, titles.keys, { it.convoId }, { it.id }) to titles
                }
                if (!requests.isCurrent(generation) || binding.searchInput.text?.toString()?.trim() != term ||
                    !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
                if (notesEnabled != NotesChat.enabled(this@SearchActivity)) {
                    refreshVisibleResults()
                    return@launch
                }
                adapter.submit(combined, titles, term)
                binding.resultList.visibility = View.VISIBLE
                binding.emptyLabel.setText(R.string.no_results)
                binding.emptyLabel.visibility = if (combined.isEmpty()) View.VISIBLE else View.GONE
                renderedSearch = true
                restoreResultFocusIfReady()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (requests.isCurrent(generation)) {
                    debouncing = false
                    resultFocus.clear()
                    binding.emptyLabel.setText(R.string.messages_search_retry)
                    binding.emptyLabel.visibility = View.VISIBLE
                }
            }
        }
    }

    override fun onStop() {
        // A conversation can become hidden while its thread is open or the search is in Recents.
        hasStopped = true
        searchPrefs.unregisterOnSharedPreferenceChangeListener(notesListener)
        focusedResultId()?.let(resultFocus::restore)
        renderedSearch = false
        resultFocus.pause()
        requests.invalidate()
        searchJob?.cancel()
        openJob?.cancel()
        debouncing = false
        binding.resultList.visibility = View.INVISIBLE
        adapter.submit(emptyList(), emptyMap(), "")
        binding.emptyLabel.visibility = View.GONE
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        searchPrefs.registerOnSharedPreferenceChangeListener(notesListener)
        if (hasStopped) {
            hasStopped = false
            lastSubmittedQuery?.let { run(it, keepRestore = true) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        lastSubmittedQuery?.let { outState.putString("submitted_search", it) }
        (focusedResultId() ?: resultFocus.restoreId)?.let { outState.putLong("focused_result_id", it) }
        super.onSaveInstanceState(outState)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        savedInstanceState.getLong("focused_result_id", RecyclerView.NO_ID)
            .takeUnless { it == RecyclerView.NO_ID }?.let(resultFocus::restore)
        savedInstanceState.getString("submitted_search")
            ?.takeIf { binding.searchInput.text?.toString()?.trim() == it }
            ?.let { run(it, keepRestore = true) }
    }

    private fun cancelPendingOpen() {
        openJob?.cancel()
        openJob = null
    }

    private fun open(row: SearchRow) {
        if (openJob?.isActive == true || !renderedSearch || lastSubmittedQuery == null ||
            binding.searchInput.text?.toString()?.trim() != lastSubmittedQuery) return
        val generation = requests.next()
        openJob = lifecycleScope.launch {
            val allowed = try {
                repo.db.withTransaction {
                    val message = repo.db.messages().searchVisibleById(row.convoId, row.id, hiddenOnly,
                        NotesChat.enabled(this@SearchActivity), NotesChat.KEY) ?: return@withTransaction false
                    message == row
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
            // Navigation may have superseded this tap while the database was checking it.
            ensureActive()
            if (!requests.isCurrent(generation) || !hasWindowFocus()) return@launch
            if (!allowed) {
                refreshVisibleResults()
                return@launch
            }
            resultFocus.restore(row.id)
            startActivity(Intent(this@SearchActivity, ThreadActivity::class.java).apply {
                putExtra(ThreadActivity.EXTRA_CONVO_ID, row.convoId)
                putExtra(ConversationPrivacy.EXTRA_SECURE_SOURCE, hiddenOnly)
                putExtra(ThreadActivity.EXTRA_TARGET_MESSAGE_ID, row.id)
            })
        }
    }

    inner class ResultAdapter(
        private val onOpen: (SearchRow) -> Unit
    ) : RecyclerView.Adapter<ResultAdapter.VH>() {

        init { setHasStableIds(true) }

        private var items: List<SearchRow> = emptyList()
        private var titles: Map<Long, String> = emptyMap()
        private var query: String = ""

        fun submit(list: List<SearchRow>, t: Map<Long, String>, q: String) {
            items = list
            titles = t
            query = q
            notifyDataSetChanged()
        }

        inner class VH(val b: ItemSuggestionBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemSuggestionBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            b.root.isFocusable = true
            b.root.background = ThemeUtils.focusFill(parent.context)
            b.root.foreground = ThemeUtils.focusStroke(parent.context)
            return VH(b)
        }

        override fun getItemCount(): Int = items.size
        override fun getItemId(position: Int): Long = items[position].id
        fun idAt(position: Int): Long? = items.getOrNull(position)?.id
        fun positionOf(id: Long): Int = items.indexOfFirst { it.id == id }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val r = items[position]
            val title = titles[r.convoId] ?: ""
            val accent = ThemeUtils.accentColor(holder.itemView.context)
            holder.b.suggestionName.text = android.text.SpannableStringBuilder()
                // the title is already bold, so bolding the match there is
                // invisible — color it with the accent instead
                .append(boldMatches(title, query, accent))
                .append("  \u00B7  ")
                .append(Formatters.listStamp(r.date))
            // show a window of the body around the match so the bolded term is
            // visible even in a long message, not just the first 120 chars
            holder.b.suggestionNumber.text = boldMatches(snippetAround(r.body, query), query)
            holder.itemView.setOnClickListener {
                val current = items.getOrNull(holder.bindingAdapterPosition)
                if (current?.id == r.id) onOpen(current)
            }
        }

        /** A ~120-char window of the body centered on the first match. */
        private fun snippetAround(body: String, q: String): String {
            if (q.isBlank() || body.length <= 120) return body.take(120)
            val idx = body.indexOf(q, ignoreCase = true)
            if (idx < 0) return body.take(120)
            val start = (idx - 40).coerceAtLeast(0)
            val end = (start + 120).coerceAtMost(body.length)
            val prefix = if (start > 0) "\u2026" else ""
            val suffix = if (end < body.length) "\u2026" else ""
            return prefix + body.substring(start, end) + suffix
        }

        /** Bold every case-insensitive occurrence of the query in the text.
         *  When matchColor is given the match is also tinted and underlined —
         *  used for the contact name, whose text is bold already so weight
         *  alone can't mark the match. */
        private fun boldMatches(
            text: String, q: String, matchColor: Int? = null
        ): CharSequence {
            if (q.isBlank()) return text
            val sp = android.text.SpannableString(text)
            var from = 0
            while (true) {
                val i = text.indexOf(q, from, ignoreCase = true)
                if (i < 0) break
                val end = i + q.length
                val flag = android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                sp.setSpan(
                    android.text.style.StyleSpan(android.graphics.Typeface.BOLD), i, end, flag
                )
                if (matchColor != null) {
                    sp.setSpan(
                        android.text.style.ForegroundColorSpan(matchColor), i, end, flag
                    )
                    sp.setSpan(android.text.style.UnderlineSpan(), i, end, flag)
                }
                from = end
            }
            return sp
        }
    }
}
