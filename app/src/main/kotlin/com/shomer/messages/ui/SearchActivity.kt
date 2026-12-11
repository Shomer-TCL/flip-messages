package com.shomer.messages.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.View
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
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
import kotlinx.coroutines.launch

class SearchActivity : BaseActivity() {
    companion object { internal const val EXTRA_HIDDEN_ONLY = "search_hidden_only" }

    private val hiddenOnly by lazy { intent.getBooleanExtra(EXTRA_HIDDEN_ONLY, false) }

    private lateinit var binding: ActivitySearchBinding
    private lateinit var repo: Repo
    private lateinit var adapter: ResultAdapter
    private var searchJob: Job? = null
    private var openJob: Job? = null
    private val requests = UiRequestGate()
    private var lastSubmittedQuery: String? = null
    private var hasStopped = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (hiddenOnly) binding.searchInput.setHint(R.string.search_hidden_chats)
        repo = Repo.get(this)

        adapter = ResultAdapter { open(it) }
        binding.resultList.layoutManager = SteadyLinearLayoutManager(this)
        binding.resultList.adapter = adapter

        binding.btnBack.setOnClickListener { finish() }
        binding.btnSearchGo.setOnClickListener {
            run(binding.searchInput.text?.toString()?.trim().orEmpty())
        }
        binding.searchInput.setOnEditorActionListener { v, _, _ ->
            run(v.text?.toString()?.trim().orEmpty())
            true
        }

        softkeys = Softkeys(this, binding.softkeyBar).also {
            it.set(
                getString(R.string.back), null, getString(R.string.menu_search),
                onLeft = { finish() },
                onRight = { run(binding.searchInput.text?.toString()?.trim().orEmpty()) }
            )
        }

        ThemeUtils.applyFocusHighlightRound(binding.btnBack, binding.btnSearchGo)
        ThemeUtils.applyFocusHighlight(binding.searchInput)

        binding.searchInput.doAfterTextChanged {
            if (lastSubmittedQuery != null && it?.toString()?.trim().orEmpty() != lastSubmittedQuery) clearResults()
        }

        if (savedInstanceState == null) {
            val initial = intent.getStringExtra("query").orEmpty()
            if (initial.isNotBlank()) {
                binding.searchInput.setText(initial)
                run(initial)
            } else {
                binding.searchInput.requestFocus()
            }
        }
    }

    private fun clearResults() {
        requests.invalidate()
        searchJob?.cancel()
        openJob?.cancel()
        lastSubmittedQuery = null
        binding.emptyLabel.visibility = View.GONE
        adapter.submit(emptyList(), emptyMap(), "")
    }

    private fun run(query: String) {
        clearResults()
        val term = query.trim()
        if (term.isEmpty()) return
        lastSubmittedQuery = term
        val generation = requests.next()
        searchJob = lifecycleScope.launch {
            val notesEnabled = NotesChat.enabled(this@SearchActivity)
            val titles = repo.db.conversations().all()
                .asSequence()
                .filter { SearchScope.includes(it.hidden, NotesChat.isNotes(it), notesEnabled, hiddenOnly) }
                .associate { it.id to it.displayTitle() }
            val body = try {
                val fts = SearchScope.prefixQuery(term)
                if (fts.isBlank()) emptyList() else repo.db.messages().search(fts, hiddenOnly)
            } catch (e: CancellationException) {
                throw e
            } catch (_: android.database.sqlite.SQLiteException) {
                emptyList()
            }
            val convoRows = titles.asSequence().filter { (_, title) -> title.contains(term, ignoreCase = true) }
                .map { (id, _) -> id }.toList().mapNotNull { id ->
                    repo.db.messages().newest(id)?.let {
                        SearchRow(it.id, id, it.body, it.date, it.isMine)
                    }
                }
            val combined = SearchScope.visibleHits(convoRows + body, titles.keys, { it.convoId }, { it.id })
            if (!requests.isCurrent(generation) || binding.searchInput.text?.toString()?.trim() != term) return@launch
            adapter.submit(combined, titles, term)
            binding.emptyLabel.visibility = if (combined.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    override fun onStop() {
        // A conversation can become hidden while its thread is open or the search is in Recents.
        hasStopped = true
        requests.invalidate()
        searchJob?.cancel()
        openJob?.cancel()
        adapter.submit(emptyList(), emptyMap(), "")
        binding.emptyLabel.visibility = View.GONE
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        if (hasStopped) {
            hasStopped = false
            lastSubmittedQuery?.let(::run)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        lastSubmittedQuery?.let { outState.putString("submitted_search", it) }
        super.onSaveInstanceState(outState)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        savedInstanceState.getString("submitted_search")
            ?.takeIf { binding.searchInput.text?.toString()?.trim() == it }
            ?.let(::run)
    }

    private fun open(row: SearchRow) {
        if (openJob?.isActive == true) return
        openJob = lifecycleScope.launch {
            val conversation = repo.db.conversations().byId(row.convoId) ?: return@launch
            if (!SearchScope.includes(conversation.hidden, NotesChat.isNotes(conversation), NotesChat.enabled(this@SearchActivity), hiddenOnly)) {
                lastSubmittedQuery?.let(::run)
                return@launch
            }
            startActivity(Intent(this@SearchActivity, ThreadActivity::class.java).apply {
                putExtra(ThreadActivity.EXTRA_CONVO_ID, row.convoId)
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
