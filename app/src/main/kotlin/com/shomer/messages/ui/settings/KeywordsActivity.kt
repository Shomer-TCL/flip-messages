package com.shomer.messages.ui.settings

import android.app.Dialog
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import androidx.core.view.doOnNextLayout
import androidx.lifecycle.lifecycleScope
import androidx.room.withTransaction
import com.shomer.messages.R
import com.shomer.messages.data.KeywordEntity
import com.shomer.messages.ui.DsmsAlertBuilder
import com.shomer.messages.ui.NumberListPicker
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Stable keypad return after edits: keep the exact keyword, or the nearest surviving row. */
internal fun keywordFocusIndex(ids: List<Long>, previousId: Long, previousPosition: Int): Int? =
    if (ids.isEmpty()) null
    else ids.indexOf(previousId).takeIf { it >= 0 } ?: previousPosition.coerceIn(0, ids.lastIndex)

/** Always entered through the existing authenticated chat-filter session, including direct in-app launches. */
class KeywordsActivity : LockedListActivity() {

    private val adapter = RowAdapter<KeywordEntity>(::keywordOptions)
    private var items = emptyList<KeywordEntity>()
    private var loadJob: Job? = null
    private var activeDialog: Dialog? = null
    private var focusHint: Pair<Long, Int>? = null
    private var generation = 0L

    override fun titleRes(): Int = R.string.keywords_title

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The same rule list must not be visible in Recents or a dialog snapshot.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        binding.list.adapter = adapter
        binding.btnAction.visibility = View.VISIBLE
        binding.btnAction.setText(R.string.add_keyword)
        binding.btnAction.setOnClickListener { addKeyword() }
    }

    override fun loadUnlocked() {
        if (!hasUnlockedScreen()) return
        val focused = binding.list.focusedChild?.let { binding.list.getChildAdapterPosition(it) }
            ?.let { at -> items.getOrNull(at)?.let { it.id to at } }
        val anchor = focusHint ?: focused
        focusHint = null
        val request = ++generation
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val loaded = repo.db.keywords().all()
            if (request != generation || !hasUnlockedScreen()) return@launch
            items = loaded
            adapter.submit(loaded.map { BoundSettingsRow(it, it.keyword, keywordSubtitle(it)) })
            setEmpty(loaded.isEmpty())
            if (anchor != null) {
                val position = keywordFocusIndex(loaded.map { it.id }, anchor.first, anchor.second)
                binding.list.post {
                    if (request != generation || !hasUnlockedScreen()) return@post
                    if (position == null) binding.btnAction.requestFocus()
                    else if (binding.list.findViewHolderForAdapterPosition(position)?.itemView?.requestFocus() != true) {
                        binding.list.scrollToPosition(position)
                        binding.list.doOnNextLayout {
                            if (request == generation && hasUnlockedScreen()) {
                                binding.list.findViewHolderForAdapterPosition(position)?.itemView?.requestFocus()
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStop() {
        // Cancel reads and close any private input/options before the inherited
        // password session can end. A later callback cannot reveal cached rows.
        ++generation
        loadJob?.cancel()
        loadJob = null
        activeDialog?.dismiss()
        activeDialog = null
        focusHint = null
        items = emptyList()
        adapter.submit(emptyList())
        binding.root.visibility = View.INVISIBLE
        super.onStop()
    }

    private fun rememberFocus(keyword: KeywordEntity) {
        val at = items.indexOfFirst { it.id == keyword.id }
        if (at >= 0) focusHint = keyword.id to at
    }

    private fun own(dialog: Dialog) {
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        activeDialog = dialog
    }

    /** Only a currently unlocked, exact row may be opened or edited. */
    private fun owns(keyword: KeywordEntity): Boolean =
        hasUnlockedScreen() && keyword in items

    private fun addKeyword() {
        if (!hasUnlockedScreen()) return
        val input = EditText(this).apply { isSaveEnabled = false }
        own(DsmsAlertBuilder(this)
            .setTitle(R.string.add_keyword)
            .setView(input)
            .setPositiveButton(R.string.add) { _, _ ->
                val k = input.text?.toString()?.trim().orEmpty()
                if (k.isNotBlank() && hasUnlockedScreen()) {
                    edit { repo.db.keywords().insert(KeywordEntity(keyword = k)) }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show())
    }

    private fun keywordSubtitle(k: KeywordEntity): String {
        val numberCount = k.numbers.split(',', ';', '\n')
            .map { it.trim() }.count { it.isNotBlank() }
        val mode = when (k.mode) {
            1 -> getString(R.string.kw_sub_non_contacts)
            3 -> getString(R.string.kw_sub_only, numberCount)
            else -> getString(R.string.kw_sub_everyone) // 0 and legacy 2
        }
        val withAllow = if (k.mode != 3 && numberCount > 0)
            "$mode \u00B7 " + getString(R.string.kw_sub_allows, numberCount)
        else mode
        return if (k.caseSensitive) "$withAllow \u00B7 Aa" else withAllow
    }

    private fun keywordOptions(k: KeywordEntity) {
        if (!owns(k)) return
        val caseLabel = getString(
            if (k.caseSensitive) R.string.kw_case_on else R.string.kw_case_off
        )
        val options = arrayOf(
            getString(R.string.kw_mode_everyone),
            getString(R.string.kw_mode_non_contacts),
            getString(R.string.kw_mode_only),
            getString(R.string.kw_mode_except),
            caseLabel,
            getString(R.string.remove)
        )
        own(DsmsAlertBuilder(this)
            .setTitle(k.keyword)
            .setItems(options) { _, which ->
                if (!owns(k)) return@setItems
                when (which) {
                    0 -> saveKeyword(k, k.copy(mode = 0))
                    1 -> saveKeyword(k, k.copy(mode = 1))
                    2 -> pickNumbers(k, 3)
                    3 -> {
                        // ALLOWED numbers: an exception layered on the current
                        // mode (block-everyone or block-non-contacts stays);
                        // from block-specific mode, block-everyone is the base
                        val base = if (k.mode == 3) 0 else k.mode
                        pickNumbers(k, base)
                    }
                    4 -> saveKeyword(k, k.copy(caseSensitive = !k.caseSensitive))
                    5 -> confirmRemove(k)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show())
    }

    private fun pickNumbers(k: KeywordEntity, mode: Int) {
        if (!owns(k)) return
        val current = k.numbers.split(',', ';', '\n')
            .map { it.trim() }.filter { it.isNotBlank() }
        own(NumberListPicker.show(
            this,
            if (mode == 3) R.string.kw_mode_only else R.string.kw_mode_except,
            current
        ) { picked ->
            saveKeyword(k, k.copy(mode = mode, numbers = picked.joinToString(",")))
        })
    }

    private fun saveKeyword(original: KeywordEntity, changed: KeywordEntity) {
        if (!owns(original) || original.id != changed.id) return
        rememberFocus(original)
        edit {
            // A concurrent restore/import must not overwrite a newer version of this row.
            repo.db.withTransaction {
                if (repo.db.keywords().all().any { it == original }) repo.db.keywords().update(changed)
            }
        }
    }

    private fun confirmRemove(k: KeywordEntity) {
        if (!owns(k)) return
        own(DsmsAlertBuilder(this)
            .setMessage(getString(R.string.remove_keyword_confirm, k.keyword))
            .setPositiveButton(R.string.remove) { _, _ ->
                if (owns(k)) {
                    rememberFocus(k)
                    edit {
                        repo.db.withTransaction {
                            if (repo.db.keywords().all().any { it == k }) repo.db.keywords().delete(k.id)
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show())
    }
}
