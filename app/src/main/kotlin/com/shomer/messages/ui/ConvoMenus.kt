package com.shomer.messages.ui

import androidx.lifecycle.lifecycleScope
import com.shomer.messages.R
import com.shomer.messages.data.ConversationEntity
import com.shomer.messages.data.Repo
import kotlinx.coroutines.launch

/**
 * Conversation actions shared by BOTH conversation menus (list long-press
 * and in-thread options). One body means the menu-parity invariant
 * (INVARIANTS #10) is structural here, not a rule to remember.
 *
 * The Customize submenus deliberately stay in their activities: they look
 * alike but their guts (background targets, style/color dialogs) are
 * activity-bound — extracting the three-line shells would add indirection
 * without removing duplication.
 *
 * [onChanged] runs (in the launch scope) after every state change —
 * MainActivity pings the ChangeBus, ThreadActivity refreshes its convo
 * state. Hide is a top-level conversation action beside Archive, not a
 * notification setting.
 */
object ConvoMenus {

    fun notifications(
        activity: BaseActivity,
        repo: Repo,
        c: ConversationEntity,
        onChanged: suspend () -> Unit
    ) {
        val items = ArrayList<Pair<String, () -> Unit>>()
        items += (if (c.muted) activity.getString(R.string.unmute)
        else activity.getString(R.string.mute)) to {
            activity.lifecycleScope.launch { repo.setMuted(c.id, !c.muted); onChanged() }
        }
        items += (if (c.notifBlocked) activity.getString(R.string.unblock_notifications)
        else activity.getString(R.string.block_notifications)) to {
            activity.lifecycleScope.launch {
                repo.setNotifBlocked(c.id, !c.notifBlocked); onChanged()
            }
        }
        if (!com.shomer.messages.data.NotesChat.isNotes(c)) items += listItem(activity, repo, c, onChanged)
        items += activity.getString(R.string.sound_and_vibration) to {
            SoundDialog.show(activity, c.id)
        }
        if (!c.isGroup) {
            val number = c.addressList().firstOrNull().orEmpty()
            val blocked = number.isNotBlank() && repo.isNumberBlocked(number)
            items += (if (blocked) activity.getString(R.string.unblock_number)
            else activity.getString(R.string.block_number)) to {
                if (blocked) {
                    activity.lifecycleScope.launch {
                        repo.unblockNumber(number)
                        com.shomer.messages.ui.DsmsToast.makeText(activity, R.string.number_unblocked,
                            android.widget.Toast.LENGTH_SHORT).show()
                        onChanged()
                    }
                } else {
                    DsmsAlertBuilder(activity)
                        .setTitle(R.string.block_number)
                        .setMessage(R.string.block_number_warning)
                        .setPositiveButton(R.string.block_number) { _, _ ->
                            activity.lifecycleScope.launch {
                                val systemOk = repo.blockNumber(number)
                                com.shomer.messages.ui.DsmsToast.makeText(activity,
                                    if (systemOk) R.string.number_blocked
                                    else R.string.number_blocked_local,
                                    android.widget.Toast.LENGTH_SHORT).show()
                                onChanged()
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
            if (com.shomer.messages.util.AutoReplyAddressPolicy.isOrdinaryPhone(number.trim()) ||
                com.shomer.messages.util.AutoReplyAddressPolicy.isReplyableShortCode(number.trim())) {
                items += activity.getString(R.string.ar_per_convo) to {
                    arOverrideDialog(activity, number)
                }
            }
        }
        DsmsAlertBuilder(activity)
            .setTitle(R.string.block_and_menu)
            .setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }
            .show()
    }

    /** Same confirmation and privacy transition for both top-level menus.
     * The thread passes onHidden to close only after the hidden bit is saved. */
    fun hideEntry(activity: BaseActivity, repo: Repo, c: ConversationEntity,
                  onHidden: () -> Unit = {}): Pair<String, () -> Unit> =
        activity.getString(R.string.hide_conversation) to {
            DsmsAlertBuilder(activity)
                .setMessage(R.string.hide_confirm)
                .setPositiveButton(R.string.hide) { _, _ ->
                    ConversationPrivacy.markHiding(activity)
                    activity.lifecycleScope.launch {
                        repo.setConvoHidden(c.id, true)
                        onHidden()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

    /** Whitelist or blacklist, whichever is in use; with neither, the blacklist can start here. */
    private fun listItem(activity: BaseActivity, repo: Repo, c: ConversationEntity,
                         onChanged: suspend () -> Unit): Pair<String, () -> Unit> {
        val mode = com.shomer.messages.util.Prefs.get(activity).chatFilterMode
        val white = mode == com.shomer.messages.util.ChatFilter.WHITELIST
        val on = repo.isOnChatList(white, c) && mode != com.shomer.messages.util.ChatFilter.OFF
        val label = activity.getString(when {
            white && on -> R.string.cf_remove_white
            white -> R.string.cf_add_white
            on -> R.string.cf_remove_black
            else -> R.string.cf_add_black
        })
        // The lists are behind their password here too, asked every time.
        fun apply() = ChatFilterPassword.ask(activity) {
            activity.lifecycleScope.launch {
                repo.changeChatList(white, listOf(c.addresses), add = !on)
                if (!white && !on) repo.setChatFilterMode(com.shomer.messages.util.ChatFilter.BLACKLIST)
                onChanged()
            }
        }
        return label to {
            // Leaving the main list deserves one question; coming back does not.
            if (white == on) DsmsAlertBuilder(activity)
                .setTitle(label)
                .setMessage(if (white && com.shomer.messages.util.Prefs.get(activity).chatFilterContacts)
                    R.string.cf_leave_white_contacts_confirm else if (white) R.string.cf_leave_white_confirm
                    else R.string.cf_leave_confirm)
                .setPositiveButton(if (white) R.string.remove else R.string.add) { _, _ -> apply() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            else apply()
        }
    }

    /** Per-conversation auto-reply override: app rules, never, or its own
     *  message for this one number. Reached from both conversation menus. */
    private fun arOverrideDialog(activity: BaseActivity, number: String) {
        val p = com.shomer.messages.util.Prefs.get(activity)
        val aliases = com.shomer.messages.util.AutoReply.overrideKeys(p, number)
        val stored = p.sp.all.filterKeys { key ->
            aliases.any { key == "ar_off_$it" || key == "ar_msg_$it" }
        }
        val custom = aliases.firstNotNullOfOrNull {
            (stored["ar_msg_$it"] as? String)?.takeIf(String::isNotBlank)
        }.orEmpty()
        val off = aliases.any { stored["ar_off_$it"] == true }
        fun save(never: Boolean, message: String) {
            // The menu may have been open while another editor changed the rule.
            val latestAliases = com.shomer.messages.util.AutoReply.overrideKeys(p, number)
            val current = p.sp.all.filterKeys { key ->
                latestAliases.any { key == "ar_off_$it" || key == "ar_msg_$it" }
            }
            if (current != stored || !p.updateArOverride(number, never, message))
                DsmsToast.makeText(activity, R.string.ar_override_save_failed, android.widget.Toast.LENGTH_LONG).show()
        }
        val state = when {
            off -> activity.getString(R.string.ar_ov_state_off)
            custom.isNotBlank() -> activity.getString(R.string.ar_ov_state_custom)
            else -> activity.getString(R.string.ar_ov_state_default)
        }
        val items = ArrayList<Pair<String, () -> Unit>>()
        items += activity.getString(R.string.ar_ov_default) to {
            save(false, "")
        }
        items += activity.getString(R.string.ar_ov_off) to {
            save(true, "")
        }
        items += activity.getString(R.string.ar_ov_msg) to {
            val input = android.widget.EditText(activity)
            input.setText(custom)
            input.setSingleLine(false)
            val box = android.widget.LinearLayout(activity).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                val pad = (16 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, 0)
            }
            box.addView(input)
            GreenKeyAlertBuilder(activity)
                .setTitle(R.string.ar_ov_msg)
                .setView(box)
                .setPositiveButton(R.string.save) { _, _ ->
                    val v = input.text.toString().trim()
                    save(false, v)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        GreenKeyAlertBuilder(activity)
            .setTitle("${activity.getString(R.string.ar_per_convo)} ($state)")
            .setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
