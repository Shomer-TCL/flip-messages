package com.shomer.messages.ui.settings

import com.shomer.messages.ui.DsmsAlertBuilder
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.shomer.messages.R
import com.shomer.messages.data.BackupHelper
import com.shomer.messages.data.BinRow
import com.shomer.messages.data.ChangeBus
import com.shomer.messages.data.ConversationEntity
import com.shomer.messages.data.KeywordEntity
import com.shomer.messages.data.Repo
import com.shomer.messages.databinding.ActivityListBinding
import com.shomer.messages.databinding.ItemSuggestionBinding
import com.shomer.messages.dpad.Dpad
import com.shomer.messages.ui.BaseActivity
import com.shomer.messages.ui.ChatBackground
import com.shomer.messages.ui.DsmsToast
import com.shomer.messages.ui.KeypadPressIdentity
import com.shomer.messages.ui.PanelSoftkeyPress
import com.shomer.messages.ui.backgroundPictureTarget
import com.shomer.messages.ui.importBackgroundPicture
import com.shomer.messages.ui.ThemeUtils
import com.shomer.messages.ui.ThreadActivity
import com.shomer.messages.util.Formatters
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

// ============================== Settings ==============================

class SettingsActivity : BaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = com.shomer.messages.databinding.ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // small accent header, same on every Settings screen: the title is
        // the name of the row that opened it
        val titleRes = intent.getIntExtra(SettingsFragment.ARG_TITLE, 0)
        binding.settingsTitle.text = getString(if (titleRes != 0) titleRes else R.string.st_settings)
        binding.settingsTitle.setTextColor(ThemeUtils.accentColor(this))
        // soft keys like the rest of the app: act on key-up (Softkeys),
        // Back = up one level (this screen closes, the one below shows)
        softkeys = com.shomer.messages.ui.Softkeys(this, binding.softkeyBar).also {
            it.set(getString(R.string.back), getString(R.string.softkey_select), null,
                onLeft = { finish() },
                onCenter = { currentFocus?.performClick() })
        }
        ThemeUtils.styleSoftkeyBar(binding.softkeyBar)
        if (savedInstanceState == null) {
            val frag = SettingsFragment().apply {
                val xml = intent.getIntExtra(SettingsFragment.ARG_XML, 0)
                if (xml != 0) arguments = Bundle().apply { putInt(SettingsFragment.ARG_XML, xml) }
            }
            supportFragmentManager.beginTransaction()
                .replace(R.id.settings_container, frag)
                .commit()
        }
    }

    override fun onPause() {
        super.onPause()
        // theme / accent / direction changes apply on next activity creation
    }

    /** Launch a document picker whose result is copied into the app-wide
     *  "all chats" background file. */
    fun pickAllThreadsBackground() {
        try {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "image/*"
            }
            startActivityForResult(i, com.shomer.messages.ui.ChatBackground.REQ_BG_DOC_ALL)
        } catch (_: Exception) {
            com.shomer.messages.ui.DsmsToast.makeText(this, R.string.no_file_picker,
                android.widget.Toast.LENGTH_LONG).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val dark = requestCode == ChatBackground.REQ_BG_DARK
        val common = requestCode == ChatBackground.REQ_BG_DOC_ALL ||
            requestCode == ChatBackground.REQ_BG_GALLERY_ALL
        val target = backgroundPictureTarget(null, common, dark) ?: return
        if (resultCode != RESULT_OK) return
        val uri = data?.data
        if (uri != null) lifecycleScope.launch { importBackgroundPicture(uri, target) }
        else DsmsToast.makeText(this, R.string.background_picture_not_saved, Toast.LENGTH_LONG).show()
    }

    class SettingsFragment : PreferenceFragmentCompat() {
        companion object {
            const val ARG_XML = "xml_res"
            const val ARG_TITLE = "title_res"
            const val REQ_PICK_BACKUP = 302
            const val REQ_PICK_SETTINGS = 303
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            val xmlRes = arguments?.getInt(ARG_XML)?.takeIf { it != 0 } ?: R.xml.preferences
            setPreferencesFromResource(xmlRes, rootKey)
            // Preserve explanations while restoring the current value preview.
            fun previews(group: androidx.preference.PreferenceGroup) {
                for (i in 0 until group.preferenceCount) {
                    val pref = group.getPreference(i)
                    val explanation = pref.summary?.toString().orEmpty().let {
                        if (pref is androidx.preference.ListPreference && (it == pref.entry?.toString() || it == "%s")) "" else it
                    }
                    when (pref) {
                        is androidx.preference.ListPreference -> pref.summaryProvider = Preference.SummaryProvider<androidx.preference.ListPreference> {
                            listOf(it.entry?.toString().orEmpty(), explanation).filter { t -> t.isNotBlank() }.distinct().joinToString(" — ")
                        }
                        is androidx.preference.TwoStatePreference -> if (pref.key != "save_to_sd") pref.summaryProvider = Preference.SummaryProvider<androidx.preference.TwoStatePreference> {
                            listOf(if (it.isChecked) "On" else "Off", explanation).filter { t -> t.isNotBlank() }.joinToString(" — ")
                        }
                    }
                    if (!pref.isSelectable && pref.summary != null && pref !is androidx.preference.PreferenceCategory) {
                        // Bottom help must be reachable by keypad, not stranded below
                        // the last focusable setting. OK opens a scrollable full copy.
                        pref.isSelectable = true
                        pref.setOnPreferenceClickListener {
                            DsmsAlertBuilder(requireContext())
                                .setTitle(pref.title ?: "Help")
                                .setView(com.shomer.messages.ui.Dialogs.scrollableMessageText(requireActivity(), pref.summary.toString()))
                                .setPositiveButton(android.R.string.ok, null).show()
                            true
                        }
                    }
                    if (pref is androidx.preference.PreferenceGroup) previews(pref)
                }
            }
            previews(preferenceScreen)
            findPreference<Preference>("open_search")?.summary = "Find a setting and see its current value"
            findPreference<Preference>("open_notifications")?.summary = "Sound, vibration, clear notifications"
            findPreference<Preference>("open_messages")?.summary = "SMS, MMS, drafts and reports"
            findPreference<Preference>("open_appearance")?.summary = "Theme, size, colours and backgrounds"
            findPreference<Preference>("open_keys")?.summary = "Softkeys, Send key and keypad help"
            findPreference<Preference>("open_storage")?.summary = "SIM messages, saved files and retention"


            find("open_keywords") { startActivity(Intent(requireContext(), KeywordsActivity::class.java)) }
            find("open_blocked") { startActivity(Intent(requireContext(), BlockedMessagesActivity::class.java)) }
            find("open_sim_messages") { startActivity(Intent(requireContext(), com.shomer.messages.ui.SimMessagesActivity::class.java)) }
            find("open_bin") { startActivity(Intent(requireContext(), RecycleBinActivity::class.java)) }
            find("open_hidden") { startActivity(Intent(requireContext(), HiddenConversationsActivity::class.java)) }
            find("open_softkeys") { startActivity(Intent(requireContext(), SoftkeyConfigActivity::class.java)) }
            // every sub-screen is its own activity (the fragment backstack
            // left the restored list unfocusable for the D-pad); hardware
            // Back / left soft key close it = up one level
            fun openXml(xml: Int, title: Int) = startActivity(
                Intent(requireContext(), SettingsActivity::class.java)
                    .putExtra(SettingsFragment.ARG_XML, xml)
                    .putExtra(SettingsFragment.ARG_TITLE, title)
            )
            find("open_notifications") { openXml(R.xml.preferences_notifications, R.string.st_notifications) }
            find("open_messages") { openXml(R.xml.preferences_messages, R.string.st_messages) }
            find("open_auto_reply") { openXml(R.xml.preferences_auto_reply, R.string.pref_auto_reply) }
            find("ar_schedules") {
                AutoReplyUi.showManager(requireActivity() as BaseActivity)
            }
            // Risky short-code sending must be expressly approved on-device.
            findPreference<androidx.preference.SwitchPreferenceCompat>("ar_blocked_short_codes")
                ?.setOnPreferenceChangeListener { pref, value ->
                    if (value != true) return@setOnPreferenceChangeListener true
                    DsmsAlertBuilder(requireContext())
                        .setTitle(R.string.ar_blocked_short_codes)
                        .setMessage(R.string.ar_short_codes_warning)
                        .setPositiveButton(R.string.ar_short_codes_enable) { _, _ ->
                            if (isAdded && activity?.isFinishing == false) {
                                (pref as androidx.preference.SwitchPreferenceCompat).isChecked = true
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                    false
                }
            // Reject bad lengths instead of silently choosing a different delay or interval.
            for (key in listOf("ar_interval_value", "ar_blocked_interval_value",
                "ar_delay_seconds", "ar_blocked_delay_seconds")) {
                val delay = key.endsWith("delay_seconds")
                findPreference<androidx.preference.EditTextPreference>(key)?.apply {
                    setOnBindEditTextListener { it.inputType = android.text.InputType.TYPE_CLASS_NUMBER }
                    setOnPreferenceChangeListener { _, value ->
                        val n = value.toString().trim().toIntOrNull()
                        val valid = n != null && n in (if (delay) 0..120 else 1..10_000)
                        if (!valid) DsmsToast.makeText(requireContext(),
                            if (delay) R.string.ar_invalid_delay else R.string.ar_invalid_interval,
                            Toast.LENGTH_LONG).show()
                        valid
                    }
                }
            }
            find("open_appearance") { openXml(R.xml.preferences_appearance, R.string.st_appearance) }
            find("open_keys") { openXml(R.xml.preferences_softkeys, R.string.st_keys) }
            find("open_chat_filter") { startActivity(Intent(requireContext(), ChatFilterActivity::class.java)) }
            findPreference<Preference>("open_chat_filter")?.summary = getString(R.string.cf_summary)
            find("open_blocked_hidden") { openXml(R.xml.preferences_blocked, R.string.st_blocked) }
            find("open_storage") { openXml(R.xml.preferences_storage, R.string.st_storage) }
            find("open_backup") { openXml(R.xml.preferences_backup, R.string.st_backup) }
            find("open_advanced") { openXml(R.xml.preferences_advanced, R.string.st_advanced) }
            find("open_carrier") { openXml(R.xml.preferences_mms_advanced, R.string.st_carrier) }
            find("open_delivery") { openXml(R.xml.preferences_delivery, R.string.st_reports) }
            find("open_advanced_display") { openXml(R.xml.preferences_advanced_display, R.string.st_more_display) }
            find("open_message_color") { openXml(R.xml.preferences_message_color, R.string.st_message_colors) }
            find("clear_mms_cache") {
                val ctx = requireContext()
                DsmsAlertBuilder(ctx)
                    .setTitle(R.string.st_clear_cache)
                    .setMessage(R.string.clear_cache_warning)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        viewLifecycleOwner.lifecycleScope.launch {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                com.shomer.messages.data.Repo.get(ctx).clearMmsCache()
                            }
                            com.shomer.messages.ui.DsmsToast.makeText(ctx, R.string.clear_cache_done, Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            // Keep per chat: one list over the SAME two saved keys as the
            // old switch + number (auto_delete_old / auto_delete_keep), so a
            // user's setting, backups and settings files carry over as-is
            find("keep_per_chat") { showKeepPerChat() }
            find("accent_picker") { showAccentPicker() }
            find("default_tone") {
                val act = requireActivity() as BaseActivity
                val prefs = com.shomer.messages.util.Prefs.get(act)
                com.shomer.messages.ui.TonePicker.pick(
                    act, prefs.defaultTone, R.string.tone_system_default
                ) { tone ->
                    prefs.defaultTone = tone
                    com.shomer.messages.notify.NotificationHelper.refreshAllChannels(act)
                    updateToneSummary()
                }
            }
            findPreference<Preference>("vibrate_mode")
                ?.setOnPreferenceChangeListener { _, _ ->
                    // channels embed the vibrate flag; rebuild them after the pref lands
                    view?.post {
                        com.shomer.messages.notify.NotificationHelper
                            .refreshAllChannels(requireContext())
                    }
                    true
                }
            find("open_search") {
                startActivity(Intent(requireContext(), com.shomer.messages.ui.SettingsSearchActivity::class.java))
            }
            find("backup_now") {
                if (com.shomer.messages.util.BackgroundTasks.running) {
                    attachTaskDialog(); return@find
                }
                // what to back up; the file goes straight to D-SMS/Backups (Saver)
                // (no "save as" picker: it is missing or awkward on keypad ROMs)
                val choices = arrayOf(
                    getString(R.string.backup_sms_only),
                    getString(R.string.backup_mms_only),
                    getString(R.string.backup_both)
                )
                DsmsAlertBuilder(requireContext())
                    .setTitle(R.string.backup_what)
                    .setItems(choices) { _, which ->
                        val content = when (which) {
                            0 -> BackupHelper.Content.SMS
                            1 -> BackupHelper.Content.MMS
                            else -> BackupHelper.Content.ALL
                        }
                        backupToDownloads(content)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            find("restore_backup") {
                if (com.shomer.messages.util.BackgroundTasks.running) {
                    attachTaskDialog(); return@find
                }
                if (BackupHelper.canRestoreMessages(requireContext())) {
                    pickRestoreFile(BackupHelper.FileKind.BACKUP)
                } else showRestoreRoleRequired()
            }
            find("save_settings") {
                val ctx = requireContext().applicationContext
                lifecycleScope.launch {
                    val out = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.shomer.messages.data.BackupHelper.saveSettingsToDownloads(ctx)
                    }
                    if (!isAdded) return@launch
                    DsmsAlertBuilder(requireContext())
                        .setMessage(out.message ?: getString(
                            if (out.ok) R.string.settings_saved else R.string.err_unknown))
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
            find("restore_settings") {
                if (com.shomer.messages.util.BackgroundTasks.running) {
                    attachTaskDialog(); return@find
                }
                pickRestoreFile(BackupHelper.FileKind.SETTINGS)
            }
            find("reimport") {
                DsmsAlertBuilder(requireContext())
                    .setTitle(R.string.st_rebuild)
                    .setView(com.shomer.messages.ui.Dialogs.scrollableMessage(
                        requireActivity(), R.string.reimport_warning))
                    .setPositiveButton(R.string.st_rebuild) { _, _ ->
                        val ctx = requireContext()
                        val bt = com.shomer.messages.util.BackgroundTasks
                        if (bt.running) { attachTaskDialog(); return@setPositiveButton }
                        val task = bt.start(ctx, R.string.reimporting,
                            R.string.reimport_done, R.string.reimport_failed) ?: return@setPositiveButton
                        attachTaskDialog()
                        bt.scope.launch {
                            try {
                                com.shomer.messages.data.Repo.get(ctx.applicationContext)
                                    .repairChats { pct -> task.report(pct.coerceIn(0, 100), null) }
                                task.finish(true)
                            } catch (_: Exception) {
                                task.finish(false)
                            }
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            findPreference<androidx.preference.ListPreference>("app_zoom")
                ?.setOnPreferenceChangeListener { pref, newValue ->
                    val entryIdx = (pref as androidx.preference.ListPreference)
                        .findIndexOfValue(newValue.toString())
                    val label = pref.entries.getOrNull(entryIdx) ?: newValue.toString()
                    DsmsAlertBuilder(requireContext())
                        .setTitle(R.string.st_app_size)
                        .setMessage(getString(R.string.resize_restart_confirm, label))
                        .setPositiveButton(R.string.resize_and_restart) { _, _ ->
                            // commit(), not apply(): apply() writes to disk on a
                            // background thread and the restart kills the process
                            // before the write lands — the classic reason the new
                            // size "didn't take"
                            com.shomer.messages.util.Prefs.get(requireContext())
                                .sp.edit().putString("app_zoom", newValue.toString()).commit()
                            restartApp()
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                    false // we persist manually after the confirmation
                }

            find("all_backgrounds") {
                val act = requireActivity()
                val host = object : com.shomer.messages.ui.ChatBackground.Host {
                    override fun applyBackgroundForCurrent() {}
                    override fun startPicturePickerForBackground(convoId: Long) {
                        // route through the hosting activity's picker (SettingsActivity
                        // forwards the result to copy into bg_all)
                        (act as? com.shomer.messages.ui.settings.SettingsActivity)
                            ?.pickAllThreadsBackground()
                    }
                }
                com.shomer.messages.ui.ChatBackground.show(
                    act, com.shomer.messages.util.Prefs.get(act),
                    com.shomer.messages.ui.ChatBackground.ALL_THREADS, host
                )
            }
            find("key_guide") { showKeyGuide() }
            find("about_footer") {
                // OK opens About (version, license, key guide). Never wired
                // before, so Settings had no way to show it.
                showAboutDetails()
                // seven taps in a row, each within 3 seconds of the last
                val now = System.currentTimeMillis()
                if (now - lastAboutTap > 3000L) aboutTaps = 0
                lastAboutTap = now
                aboutTaps++
                if (aboutTaps >= 7) {
                    aboutTaps = 0
                    // themed like every other toast
                    com.shomer.messages.ui.DsmsToast.makeText(
                        requireContext(), getString(R.string.onions_toast), Toast.LENGTH_LONG
                    ).apply { setGravity(android.view.Gravity.CENTER, 0, 0) }.show()
                }
            }
            // About: app name + version (credit/license in the details pop-up).
            // Version comes from the installed package (= versionName in
            // app/build.gradle.kts), so it always matches the build.
            findPreference<androidx.preference.Preference>("about_footer")?.let { pref ->
                val v = try {
                    requireContext().packageManager
                        .getPackageInfo(requireContext().packageName, 0).versionName
                } catch (_: Exception) { "" }
                // short, one line: app name + version (details on OK)
                pref.title = getString(R.string.st_about)
                pref.summary = getString(R.string.about_app_name) + " " + v
            }
            val customUaPref =
                findPreference<androidx.preference.EditTextPreference>("mms_custom_ua")
            val customUaProfPref =
                findPreference<androidx.preference.EditTextPreference>("mms_custom_uaprof")
            val profilePref =
                findPreference<androidx.preference.ListPreference>("mms_client_profile")
            // the custom fields belong to the picker: shown only when Custom is chosen
            fun showCustomFields(value: String?) {
                val custom = value == "custom"
                customUaPref?.isVisible = custom
                customUaProfPref?.isVisible = custom
            }
            showCustomFields(profilePref?.value)
            val reseedIdentity = androidx.preference.Preference.OnPreferenceChangeListener { pref, newValue ->
                if (pref.key == "mms_client_profile") showCustomFields(newValue as? String)
                // re-seed the MMS config immediately; also applied at startup
                view?.post {
                    com.shomer.messages.util.MmsUserAgent
                        .applyToConfig(requireContext())
                }
                true
            }
            profilePref?.onPreferenceChangeListener = reseedIdentity
            customUaPref?.onPreferenceChangeListener = reseedIdentity
            customUaProfPref?.onPreferenceChangeListener = reseedIdentity
            findPreference<androidx.preference.SwitchPreferenceCompat>("softkeys_focusable")
                ?.setOnPreferenceChangeListener { pref, newValue ->
                    if (newValue == true) {
                        DsmsAlertBuilder(requireContext())
                            .setTitle(R.string.pref_softkeys_focusable)
                            .setMessage(R.string.softkeys_focusable_warning)
                            .setPositiveButton(android.R.string.ok) { _, _ ->
                                (pref as androidx.preference.SwitchPreferenceCompat).isChecked = true
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                        false
                    } else true
                }
            find("sent_color") {
                val act = requireActivity()
                com.shomer.messages.ui.ChatBackground.chooseColor(
                    act,
                    topOptionRes = R.string.sent_color_accent,
                    onTop = {
                        // default: follow the accent (clears any custom color)
                        com.shomer.messages.util.Prefs.get(act).sentColor = ""
                        com.shomer.messages.ui.DsmsToast.makeText(act, R.string.sent_color_set, Toast.LENGTH_SHORT).show()
                    }
                ) { hex ->
                    com.shomer.messages.util.Prefs.get(act).sentColor = hex
                    com.shomer.messages.ui.DsmsToast.makeText(act, R.string.sent_color_set, Toast.LENGTH_SHORT).show()
                }
            }
            find("incoming_color") {
                val act = requireActivity()
                com.shomer.messages.ui.ChatBackground.chooseColor(
                    act,
                    topOptionRes = R.string.incoming_color_accent,
                    onTop = {
                        // accent-colored incoming bubbles (a lighter accent tint)
                        com.shomer.messages.util.Prefs.get(act).incomingColor = "accent"
                        ChangeBus.ping()
                        com.shomer.messages.ui.DsmsToast.makeText(act, R.string.incoming_color_set, Toast.LENGTH_SHORT).show()
                    }
                ) { hex ->
                    com.shomer.messages.util.Prefs.get(act).incomingColor = hex
                    ChangeBus.ping()
                    com.shomer.messages.ui.DsmsToast.makeText(act, R.string.incoming_color_set, Toast.LENGTH_SHORT).show()
                }
            }
            find("export_contacts") {
                val ctx = requireContext()
                DsmsAlertBuilder(ctx)
                    .setTitle(R.string.pref_export_contacts)
                    .setMessage(R.string.export_contacts_confirm)
                    .setPositiveButton(R.string.export_go) { _, _ ->
                        com.shomer.messages.ui.DsmsToast.makeText(ctx, R.string.exporting_contacts, Toast.LENGTH_SHORT).show()
                        viewLifecycleOwner.lifecycleScope.launch {
                            val app = ctx.applicationContext
                            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                                .format(java.util.Date())
                            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                val target = com.shomer.messages.ui.Saver.openNew(app, "contacts-$stamp.vcf",
                                    "text/x-vcard", com.shomer.messages.ui.Saver.Kind.CONTACTS)
                                    ?: return@withContext app.getString(R.string.export_contacts_failed)
                                var published = false
                                try {
                                    val count = target.out.bufferedWriter(Charsets.UTF_8).use {
                                        com.shomer.messages.util.ContactVcf.exportAll(app, it)
                                    }
                                    if (count == 0) {
                                        app.getString(R.string.export_contacts_empty)
                                    } else {
                                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                                        target.publish()
                                        published = true
                                        app.getString(R.string.export_contacts_done, target.label)
                                    }
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    app.getString(R.string.export_contacts_failed)
                                } finally {
                                    if (!published) target.discard()
                                }
                            }
                            com.shomer.messages.ui.DsmsToast.makeText(ctx, result, Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            find("save_diag_log") {
                val ctx = requireContext()
                viewLifecycleOwner.lifecycleScope.launch {
                    val f = com.shomer.messages.util.DiagLog.file(ctx)
                    val loc = if (!f.exists()) null else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.shomer.messages.ui.Saver
                        .save(ctx, f, "messages-log.txt", "text/plain",
                            com.shomer.messages.ui.Saver.Kind.LOGS) }
                    com.shomer.messages.ui.DsmsToast.makeText(ctx,
                        if (loc != null) ctx.getString(R.string.log_saved, loc)
                        else ctx.getString(R.string.log_empty),
                        Toast.LENGTH_LONG).show()
                }
            }
            find("import_phone") {
                val ok = com.shomer.messages.util.PhoneImport.startManual(requireContext())
                if (ok || com.shomer.messages.util.BackgroundTasks.current?.titleRes == R.string.import_title) {
                    com.shomer.messages.ui.TaskDialogs.attach(requireActivity())
                } else com.shomer.messages.ui.DsmsToast.makeText(
                    requireContext(), R.string.import_busy, Toast.LENGTH_LONG).show()
            }
            find("resync") {
                Repo.get(requireContext()).syncRecentFromTelephony()
                com.shomer.messages.ui.DsmsToast.makeText(requireContext(), R.string.resync_started, Toast.LENGTH_SHORT).show()
            }
            find("refresh_contacts") {
                Repo.get(requireContext()).refreshContactNames(force = true)
                com.shomer.messages.ui.DsmsToast.makeText(requireContext(), R.string.contacts_refreshing, Toast.LENGTH_SHORT).show()
            }

            // restart-sensitive prefs: recreate the settings screen so the change is visible
            for (key in listOf("layout_direction", "ui_scale", "focus_stroke")) {
                findPreference<Preference>(key)?.setOnPreferenceChangeListener { _, _ ->
                    view?.post { activity?.recreate() }
                    true
                }
            }
            // theme: apply the new light/dark mode at once. AppCompat then
            // rebuilds EVERY open screen (this one included) when the mode
            // really changes; the generation bump makes any screen it missed
            // rebuild when it comes back to the front.
            find("theme") { showThemePicker() }
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            // rows carry their own accent focus outline; no grey lines
            setDivider(null)
            val pad = (4 * resources.displayMetrics.density).toInt()
            listView.setPadding(0, pad, 0, pad)
            listView.clipToPadding = false
            // smooth D-pad glide, no flicker animations
            listView.layoutManager = com.shomer.messages.ui.SteadyLinearLayoutManager(requireContext())
            listView.itemAnimator = null
        }

        /** Kill and relaunch so the new size applies to EVERY screen at once. */
        private fun restartApp() {
            val ctx = requireContext().applicationContext
            val intent = android.content.Intent(ctx,
                com.shomer.messages.ui.MainActivity::class.java)
            val restart = android.content.Intent.makeRestartActivityTask(intent.component)
            ctx.startActivity(restart)
            Runtime.getRuntime().exit(0)
        }

        private fun find(key: String, action: () -> Unit) {
            findPreference<Preference>(key)?.setOnPreferenceClickListener { action(); true }
        }

        private val changeToast =
            android.content.SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
                if (key == null) return@OnSharedPreferenceChangeListener
                val pref = findPreference<Preference>(key) ?: return@OnSharedPreferenceChangeListener
                val title = pref.title?.toString().orEmpty()
                if (title.isNotBlank()) {
                    com.shomer.messages.ui.DsmsToast.makeText(requireContext(),
                        getString(R.string.setting_updated_fmt, title), Toast.LENGTH_SHORT).show()
                }
            }

        // ListPreference.onClick opens the dialog before any click
        // listener, so intercept here to keep a themed picker with a preview.
        override fun onDisplayPreferenceDialog(preference: Preference) {
            if (preference.key == "vibrate_pattern") {
                val act = requireActivity() as BaseActivity
                val pref = preference as androidx.preference.ListPreference
                com.shomer.messages.ui.VibrationPatternPicker.show(
                    act, pref.value
                ) { chosen ->
                    pref.value = chosen
                    com.shomer.messages.notify.NotificationHelper
                        .refreshAllChannels(act)
                }
                return
            }
            super.onDisplayPreferenceDialog(preference)
        }

        override fun onResume() {
            preferenceManager.sharedPreferences
                ?.registerOnSharedPreferenceChangeListener(changeToast)
            super.onResume()
            activity?.intent?.getStringExtra("focus_preference")?.let { key ->
                view?.post {
                    scrollToPreference(key)
                    val pos = (listView.adapter as? androidx.preference.PreferenceGroup.PreferencePositionCallback)
                        ?.getPreferenceAdapterPosition(key) ?: -1
                    if (pos >= 0) listView.post { listView.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus() }
                }
                activity?.intent?.removeExtra("focus_preference")
            }
            updateAccentSummary()
            updateThemeSummary()
            updateToneSummary()
            updateKeepSummary()
            updateBackupSummaries()
            // "Save to SD card" is only selectable while a card is mounted;
            // re-checked here so inserting/removing a card takes effect on
            // return without reopening settings. The pref VALUE is left alone —
            // the save path falls back to phone storage when the card is gone
            // and resumes SD saving when it comes back.
            findPreference<androidx.preference.SwitchPreferenceCompat>("save_to_sd")?.apply {
                val present = com.shomer.messages.ui.Saver
                    .sdCardPresent(requireContext())
                isEnabled = present
                summary = getString(
                    if (present) R.string.pref_save_to_sd_summary
                    else R.string.pref_save_to_sd_none
                )
            }
        }

        override fun onPause() {
            super.onPause()
            preferenceManager.sharedPreferences
                ?.unregisterOnSharedPreferenceChangeListener(changeToast)
        }

        private fun updateToneSummary() {
            val act = activity as? BaseActivity ?: return
            val prefs = com.shomer.messages.util.Prefs.get(act)
            findPreference<Preference>("default_tone")?.summary =
                com.shomer.messages.ui.TonePicker.toneName(
                    act, prefs.defaultTone, R.string.tone_system_default
                )
        }

        private fun accentOptions(): List<Triple<String, String, Int>> {
            val ctx = requireContext()
            fun c(res: Int) = androidx.core.content.ContextCompat.getColor(ctx, res)
            return listOf(
                Triple("system", getString(R.string.accent_system),
                    com.shomer.messages.ui.ThemeUtils.accentColor(ctx)),
                Triple("shomer", getString(R.string.accent_shomer_name), c(R.color.accent_shomer)),
                Triple("blue", getString(R.string.accent_blue_name), c(R.color.accent_blue)),
                Triple("teal", getString(R.string.accent_teal_name), c(R.color.accent_teal)),
                Triple("green", getString(R.string.accent_green_name), c(R.color.accent_green)),
                Triple("orange", getString(R.string.accent_orange_name), c(R.color.accent_orange)),
                Triple("red", getString(R.string.accent_red_name), c(R.color.accent_red)),
                Triple("purple", getString(R.string.accent_purple_name), c(R.color.accent_purple)),
                Triple("pink", getString(R.string.accent_pink_name), c(R.color.accent_pink)),
                Triple("gray", getString(R.string.accent_gray_name), c(R.color.accent_gray)),
                Triple("amber", getString(R.string.accent_amber_name), c(R.color.accent_amber)),
                Triple("gold", getString(R.string.accent_gold_name), c(R.color.accent_gold)),
                Triple("coral", getString(R.string.accent_coral_name), c(R.color.accent_coral)),
                Triple("crimson", getString(R.string.accent_crimson_name), c(R.color.accent_crimson)),
                Triple("rose", getString(R.string.accent_rose_name), c(R.color.accent_rose)),
                Triple("violet", getString(R.string.accent_violet_name), c(R.color.accent_violet)),
                Triple("indigo", getString(R.string.accent_indigo_name), c(R.color.accent_indigo)),
                Triple("sky", getString(R.string.accent_sky_name), c(R.color.accent_sky)),
                Triple("cyan", getString(R.string.accent_cyan_name), c(R.color.accent_cyan)),
                Triple("mint", getString(R.string.accent_mint_name), c(R.color.accent_mint)),
                Triple("lime", getString(R.string.accent_lime_name), c(R.color.accent_lime)),
                Triple("olive", getString(R.string.accent_olive_name), c(R.color.accent_olive)),
                Triple("brown", getString(R.string.accent_brown_name), c(R.color.accent_brown)),
                Triple("slate", getString(R.string.accent_slate_name), c(R.color.accent_slate))
            )
        }

        /** (value, label, dot colour, page colour) for every theme. */
        private fun themeOptions(): List<Pair<String, String>> {
            val labels = resources.getStringArray(R.array.theme_entries)
            val values = resources.getStringArray(R.array.theme_values)
            return values.indices.map { values[it] to labels[it] }
        }

        private fun themeDot(v: String): Pair<Int, Int> = when (v) {
            // (fill, ring): page colour of the theme, ring = its surface/text
            "light" -> 0xFFD9E6F2.toInt() to 0xFF1F5FBF.toInt()
            "dark" -> 0xFF0B2545.toInt() to 0xFF9E9E9E.toInt()
            "shomer" -> 0xFF0B0E13.toInt() to 0xFF3D8BFF.toInt()
            "graphite" -> 0xFF191F27.toInt() to 0xFFB6C3D3.toInt()
            "dusk" -> 0xFF24212C.toInt() to 0xFFC5B7CE.toInt()
            "linen" -> 0xFFF6F2EA.toInt() to 0xFF6C6357.toInt()
            else -> 0xFF9E9E9E.toInt() to 0xFF616161.toInt()   // follow system
        }

        private fun updateThemeSummary() {
            val cur = com.shomer.messages.util.Prefs.get(requireContext()).theme
            findPreference<Preference>("theme")?.summary =
                themeOptions().firstOrNull { it.first == cur }?.second ?: cur
        }

        /** Theme picker: a dot in each theme's colours, opens on the current
         *  one. Applies at once: the generation bump rebuilds every screen. */
        private fun showThemePicker() {
            val ctx = requireContext()
            val prefs = com.shomer.messages.util.Prefs.get(ctx)
            val options = themeOptions()
            val checked = options.indexOfFirst { it.first == prefs.theme }.coerceAtLeast(0)
            val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }
            val adapter = object : android.widget.ArrayAdapter<Pair<String, String>>(ctx, 0, options) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val item = options[position]
                    val row = (convertView as? android.widget.LinearLayout)
                        ?: android.widget.LinearLayout(ctx).apply {
                            orientation = android.widget.LinearLayout.HORIZONTAL
                            gravity = android.view.Gravity.CENTER_VERTICAL
                            setPadding(dp(12), dp(8), dp(12), dp(8))
                            addView(View(ctx).apply {
                                layoutParams = android.widget.LinearLayout.LayoutParams(dp(22), dp(22))
                                    .apply { marginEnd = dp(16) }
                            })
                            addView(android.widget.TextView(ctx).apply { textSize = 16f; layoutParams = android.widget.LinearLayout.LayoutParams(0, -2, 1f) })
                        }
                    val (fill, ring) = themeDot(item.first)
                    row.getChildAt(0).background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(fill); setStroke(dp(2), ring)
                    }
                    (row.getChildAt(1) as android.widget.TextView).text =
                        if (position == checked) "${item.second}  \u2713" else item.second
                    ThemeUtils.applyDialogRowFocusGroup(row)
                    return row
                }
            }
            DsmsAlertBuilder(ctx)
                .setCustomTitle(com.shomer.messages.ui.Dialogs.title(
                    requireActivity(), getString(R.string.pref_theme)))
                .setAdapter(adapter) { _, which ->
                    val v = options[which].first
                    if (v == prefs.theme) return@setAdapter
                    prefs.sp.edit().putString("theme", v).apply()
                    val act = requireActivity()
                    com.shomer.messages.ui.ThemeUtils.bumpThemeGeneration()
                    com.shomer.messages.ui.ThemeUtils.applyNightModeValue(v)
                    // now, or as soon as this pop-up is gone
                    (act as com.shomer.messages.ui.BaseActivity).rebuildIfThemeChanged()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
                .also { it.window?.decorView?.setTag(R.id.dsms_default_row, checked) }
        }

        private fun updateAccentSummary() {
            val current = com.shomer.messages.util.Prefs.get(requireContext()).accent
            findPreference<Preference>("accent_picker")?.summary =
                accentOptions().firstOrNull { it.first == current }?.second ?: current
        }

        /** Accent picker with a color swatch beside each name. */
        private var aboutTaps = 0
        private var lastAboutTap = 0L

        private fun showAboutDetails() {
            val ctx = requireContext()
            val version = try {
                ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
            } catch (_: Exception) { "" }
            val msg = getString(R.string.about_details, version) + "\n\n" + getString(R.string.keys_help)
            val view = com.shomer.messages.ui.Dialogs
                .scrollableMessageText(requireActivity(), msg)
            // D-pad: the text takes focus so UP/DOWN scroll it
            view.isFocusable = true
            DsmsAlertBuilder(ctx)
                .setCustomTitle(com.shomer.messages.ui.Dialogs
                    .title(requireActivity(), getString(R.string.about_app_name)))
                .setView(view)
                .setPositiveButton(R.string.about_open_repo) { _, _ ->
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(
                            "https://github.com/" + com.shomer.messages.ui.settings.aboutRepo())))
                    } catch (_: Exception) {}
                }
                .setNegativeButton(android.R.string.ok, null)
                .show()
        }

        /** Settings > About > Key guide: the scroll keys, D-pad scrollable. */
        private fun showKeyGuide() {
            val view = com.shomer.messages.ui.Dialogs
                .scrollableMessageText(requireActivity(), getString(R.string.keys_help))
            view.isFocusable = true
            DsmsAlertBuilder(requireContext())
                .setCustomTitle(com.shomer.messages.ui.Dialogs
                    .title(requireActivity(), getString(R.string.key_guide_title)))
                .setView(view)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            view.requestFocus()
        }

        /** Backup & restore subtitles: the real folder in use right now
         *  (top of storage, Download/D-SMS, or the SD card). */
        private fun updateBackupSummaries() {
            val ctx = context ?: return
            val S = com.shomer.messages.ui.Saver
            findPreference<Preference>("backup_now")?.summary =
                getString(R.string.st_backup_now_sum, S.currentFolder(ctx, com.shomer.messages.ui.Saver.Kind.BACKUPS))
            findPreference<Preference>("save_settings")?.summary =
                getString(R.string.st_save_settings_sum, S.currentFolder(ctx, com.shomer.messages.ui.Saver.Kind.SETTINGS))
            findPreference<Preference>("export_contacts")?.summary =
                getString(R.string.st_export_contacts_sum, S.currentFolder(ctx, com.shomer.messages.ui.Saver.Kind.CONTACTS))
        }

        private val keepCounts = intArrayOf(100, 500, 1000, 2000, 5000)

        /** "All messages" when auto-delete is off, else "Last N messages". */
        private fun updateKeepSummary() {
            val pref = findPreference<Preference>("keep_per_chat") ?: return
            val prefs = com.shomer.messages.util.Prefs.get(requireContext())
            pref.summary = if (!prefs.autoDeleteOld) getString(R.string.st_keep_all)
                else getString(R.string.st_keep_n, prefs.autoDeleteKeep)
        }

        /** Keep per chat: All / 100 … 5000 / Other. Reads and writes the old
         *  keys (auto_delete_old + auto_delete_keep): All = off, a number =
         *  on with that count. The cursor starts on the current choice. */
        private fun showKeepPerChat() {
            val ctx = requireContext()
            val prefs = com.shomer.messages.util.Prefs.get(ctx)
            val on = prefs.autoDeleteOld
            val keep = prefs.autoDeleteKeep
            val custom = on && keep !in keepCounts
            val labels = ArrayList<String>()
            labels.add(getString(R.string.st_keep_all))
            keepCounts.forEach { labels.add(getString(R.string.st_keep_n, it)) }
            labels.add(if (custom) getString(R.string.st_keep_other_n, keep) else getString(R.string.st_keep_other))
            val last = labels.size - 1
            val checked = when {
                !on -> 0
                custom -> last
                else -> keepCounts.indexOf(keep) + 1
            }
            DsmsAlertBuilder(ctx)
                .setCustomTitle(com.shomer.messages.ui.Dialogs.title(
                    requireActivity(), getString(R.string.st_keep)))
                .setSingleChoiceItems(labels.toTypedArray(), checked) { d, which ->
                    d.dismiss()
                    when (which) {
                        checked -> if (which == last) askKeepCount(keep)
                        0 -> { prefs.autoDeleteOld = false; keepChanged() }
                        last -> askKeepCount(keep)
                        else -> applyKeep(keepCounts[which - 1])
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        private fun keepChanged() {
            updateKeepSummary()
            com.shomer.messages.ui.DsmsToast.makeText(requireContext(),
                getString(R.string.setting_updated_fmt, getString(R.string.st_keep)),
                Toast.LENGTH_SHORT).show()
        }

        /** Turning it on warns first (old messages are deleted for good). */
        private fun applyKeep(n: Int) {
            val ctx = requireContext()
            val prefs = com.shomer.messages.util.Prefs.get(ctx)
            if (prefs.autoDeleteOld) {
                prefs.autoDeleteKeep = n
                keepChanged()
                askApplyNow(n)
                return
            }
            DsmsAlertBuilder(ctx)
                .setTitle(R.string.st_keep)
                .setMessage(R.string.auto_delete_warning)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    // count first, then on: never enforce the old count
                    prefs.autoDeleteKeep = n
                    prefs.autoDeleteOld = true
                    keepChanged()
                    askApplyNow(n)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        private fun askKeepCount(current: Int) {
            val ctx = requireContext()
            val input = android.widget.EditText(ctx).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setText(current.toString())
                setSelection(text.length)
            }
            DsmsAlertBuilder(ctx)
                .setTitle(R.string.auto_delete_count_title)
                .setView(input)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val n = input.text.toString().toIntOrNull()?.coerceAtLeast(1)
                        ?: return@setPositiveButton
                    applyKeep(n)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        /** Same "Apply now?" step as before: trims long chats right away. */
        private fun askApplyNow(keep: Int) {
            val ctx = requireContext()
            DsmsAlertBuilder(ctx)
                .setMessage(getString(R.string.auto_delete_apply_warning, keep))
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    viewLifecycleOwner.lifecycleScope.launch {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            com.shomer.messages.data.Repo.get(ctx)
                                .enforceAutoDelete(keep)
                        }
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        private fun showAccentPicker() {
            val ctx = requireContext()
            val options = accentOptions()
            val prefs = com.shomer.messages.util.Prefs.get(ctx)
            val checked = options.indexOfFirst { it.first == prefs.accent }.coerceAtLeast(0)
            val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }

            val adapter = object : android.widget.ArrayAdapter<Triple<String, String, Int>>(
                ctx, 0, options
            ) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val item = options[position]
                    val row = (convertView as? android.widget.LinearLayout)
                        ?: android.widget.LinearLayout(ctx).apply {
                            orientation = android.widget.LinearLayout.HORIZONTAL
                            gravity = android.view.Gravity.CENTER_VERTICAL
                            setPadding(dp(12), dp(8), dp(12), dp(8))
                            addView(View(ctx).apply {
                                layoutParams = android.widget.LinearLayout.LayoutParams(dp(22), dp(22))
                                    .apply { marginEnd = dp(16) }
                            })
                            addView(android.widget.TextView(ctx).apply { textSize = 16f; layoutParams = android.widget.LinearLayout.LayoutParams(0, -2, 1f) })  // Settings-size text
                        }
                    val swatch = row.getChildAt(0)
                    val label = row.getChildAt(1) as android.widget.TextView
                    swatch.background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(item.third)
                    }
                    label.text = if (position == checked) "${item.second}  \u2713" else item.second
                    ThemeUtils.applyDialogRowFocusGroup(row)
                    return row
                }
            }

            DsmsAlertBuilder(ctx)
                .setCustomTitle(com.shomer.messages.ui.Dialogs.title(
                    requireActivity(), getString(R.string.pref_accent)))
                .setAdapter(adapter) { _, which ->
                    prefs.sp.edit().putString("accent", options[which].first).apply()
                    com.shomer.messages.ui.ThemeUtils.bumpThemeGeneration()
                    requireActivity().recreate()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
                // cursor starts on the chosen color (DialogPolish.startFocus)
                .also { it.window?.decorView?.setTag(R.id.dsms_default_row, checked) }
        }

        @Deprecated("Deprecated in Java")
        override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
            super.onActivityResult(requestCode, resultCode, data)
            val uri = data?.data ?: return
            if (resultCode != android.app.Activity.RESULT_OK) return
            when (requestCode) {
                // A late result from an older version must never overwrite a document.
                301 -> com.shomer.messages.ui.DsmsToast.makeText(requireContext(), R.string.backup_use_new_file,
                    android.widget.Toast.LENGTH_LONG).show()
                REQ_PICK_BACKUP -> preparePickedRestore(BackupHelper.FileKind.BACKUP, uri)
                REQ_PICK_SETTINGS -> preparePickedRestore(BackupHelper.FileKind.SETTINGS, uri)
            }
        }

        private var pickedRestoreNameJob: kotlinx.coroutines.Job? = null

        private fun preparePickedRestore(kind: BackupHelper.FileKind, uri: android.net.Uri) {
            val resolver = requireContext().applicationContext.contentResolver
            pickedRestoreNameJob?.cancel()
            pickedRestoreNameJob = viewLifecycleOwner.lifecycleScope.launch {
                val name = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    // Even if a provider delays the query, the settings window stays usable.
                    // Cancelled work must never open a stale confirmation on return.
                    val label = try {
                        resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                            null, null, null)?.use { cursor ->
                            if (cursor.moveToFirst()) cursor.getString(0) else null
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    label?.takeUnless { it.isBlank() } ?: uri.lastPathSegment ?: uri.toString()
                }
                ensureActive()
                if (isAdded && !requireActivity().isFinishing &&
                    viewLifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                    confirmRestore(kind, uri, name)
                }
            }
        }

        private fun backupToDownloads(
            content: com.shomer.messages.data.BackupHelper.Content
        ) {
            val ctx = requireContext()
            val bt = com.shomer.messages.util.BackgroundTasks
            if (bt.running) { attachTaskDialog(); return }
            val task = bt.start(ctx, R.string.backing_up, R.string.backup_done, R.string.backup_failed,
                cancellable = true) ?: return
            attachTaskDialog()
            bt.scope.launch {
                val out = try {
                    com.shomer.messages.data.BackupHelper
                        .exportToDownloads(ctx.applicationContext, content) { p, d ->
                            if (task.cancelRequested) throw com.shomer.messages.data.BackupHelper.Cancelled()
                            task.report(p, d)
                        }
                } catch (e: com.shomer.messages.data.BackupHelper.Cancelled) {
                    com.shomer.messages.data.BackupHelper.Outcome(true,
                        ctx.getString(R.string.backup_cancelled), cancelled = true)
                } catch (e: Throwable) {
                    com.shomer.messages.data.BackupHelper.Outcome(false,
                        com.shomer.messages.data.BackupHelper
                            .reasonFor(ctx.applicationContext, e, reading = false))
                }
                task.finish(out.ok, out.message, cancelled = out.cancelled)
            }
        }

        // ---------------- restore: choose one file ----------------

        private fun showRestoreRoleRequired() {
            DsmsAlertBuilder(requireContext())
                .setMessage(R.string.restore_requires_default_sms)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }

        private fun pickRestoreFile(kind: BackupHelper.FileKind) {
            val req = if (kind == BackupHelper.FileKind.BACKUP) REQ_PICK_BACKUP else REQ_PICK_SETTINGS
            // System providers grant access to the picked document only. Keep loose
            // MIME filtering for older ZIP/JSON files a provider labels generically.
            for (action in listOf(Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT)) {
                val intent = Intent(action).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, req)
                    return
                } catch (_: android.content.ActivityNotFoundException) {
                    // Some keypad ROMs ship without DocumentsUI.
                } catch (_: SecurityException) {
                    // A ROM may advertise an unavailable picker.
                }
            }
            showLocalRestoreFallback(kind)
        }

        private fun showLocalRestoreFallback(kind: BackupHelper.FileKind) {
            val ctx = requireContext().applicationContext
            lifecycleScope.launch {
                val files = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { BackupHelper.findLocal(ctx, kind) }.getOrDefault(emptyList())
                }
                if (!isAdded) return@launch
                if (files.isEmpty()) {
                    chooseBackupFolder(kind)
                    return@launch
                }
                val title = if (kind == BackupHelper.FileKind.BACKUP) R.string.pick_backup
                    else R.string.pick_settings_file
                val labels = files.map { f ->
                    if (f.where.isBlank()) f.displayName else f.displayName + "\n" + f.where
                } + getString(R.string.select_manually)
                DsmsAlertBuilder(requireContext())
                    .setTitle(title)
                    .setItems(labels.toTypedArray()) { _, which ->
                        files.getOrNull(which)?.let { confirmRestore(kind, it.uri, it.displayName) }
                            ?: chooseBackupFolder(kind)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }

        private fun chooseBackupFolder(kind: BackupHelper.FileKind) {
            // Pickerless ROM fallback: select a known backup folder explicitly.
            // Never walk the whole device or ask for all-files permission.
            val ctx = requireContext()
            val folders = BackupHelper.legacyRestoreFolders(ctx, kind)
                .filter { (folder, _) -> folder.isDirectory && folder.canRead() }
            if (folders.isEmpty()) {
                DsmsAlertBuilder(ctx)
                    .setMessage(R.string.restore_no_accessible_folder)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
                return
            }
            DsmsAlertBuilder(ctx)
                .setTitle(R.string.restore_choose_folder)
                .setItems(folders.map { it.second }.toTypedArray()) { _, which ->
                    val (folder, _) = folders[which]
                    val suffixes = if (kind == BackupHelper.FileKind.BACKUP) listOf(".zip")
                        else listOf(".json", ".zip")
                    com.shomer.messages.ui.FileBrowserDialog.show(requireActivity(), suffixes,
                        onPick = { uri, name -> if (isAdded) confirmRestore(kind, uri, name) },
                        start = folder, boundary = folder)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        private fun confirmRestore(
            kind: com.shomer.messages.data.BackupHelper.FileKind,
            uri: android.net.Uri, name: String
        ) {
            if (!isAdded) return
            if (kind == BackupHelper.FileKind.BACKUP) {
                if (!BackupHelper.canRestoreMessages(requireContext())) {
                    showRestoreRoleRequired()
                    return
                }
                val text = getString(R.string.restore_confirm_file, name) + "\n\n" +
                    getString(R.string.restore_warning)
                DsmsAlertBuilder(requireContext())
                    .setTitle(R.string.restore_title)
                    .setView(com.shomer.messages.ui.Dialogs.scrollableMessageText(
                        requireActivity(), text))
                    .setPositiveButton(R.string.restore) { _, _ -> runRestoreTask(uri) }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            } else {
                DsmsAlertBuilder(requireContext())
                    .setTitle(R.string.pref_restore_settings)
                    .setMessage(getString(R.string.restore_settings_confirm, name))
                    .setPositiveButton(R.string.restore) { _, _ -> restoreSettingsFrom(uri) }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }

        private fun restoreSettingsFrom(uri: android.net.Uri) {
            val ctx = requireContext().applicationContext
            lifecycleScope.launch {
                val out = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.shomer.messages.data.BackupHelper.restoreSettings(ctx, uri)
                }
                if (!isAdded) return@launch
                val act = requireActivity()
                DsmsAlertBuilder(act)
                    .setMessage(out.message ?: getString(
                        if (out.ok) R.string.settings_restored else R.string.err_unknown))
                    .setPositiveButton(android.R.string.ok, null)
                    .setOnDismissListener {
                        // rebuild the screen so theme / sizes / keys take effect
                        if (out.settingsApplied && !act.isFinishing) act.recreate()
                    }
                    .show()
            }
        }

        /** Progress dialog for the app-wide task, detachable to the background. */
        private fun attachTaskDialog() {
            com.shomer.messages.ui.TaskDialogs.attach(requireActivity())
        }

        private fun runRestoreTask(uri: android.net.Uri) {
            val ctx = requireContext()
            val bt = com.shomer.messages.util.BackgroundTasks
            if (bt.running) { attachTaskDialog(); return }
            val task = bt.start(ctx, R.string.restoring, R.string.restore_done, R.string.restore_failed,
                cancellable = true) ?: return
            attachTaskDialog()
            bt.scope.launch {
                val out = try {
                    BackupHelper.restore(ctx.applicationContext, uri, BackupHelper.Progress(task::report),
                        cancelled = { task.cancelRequested }, stopNotAllowed = task::disallowCancel)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    task.finish(false)
                    throw e
                } catch (e: Exception) {
                    BackupHelper.Outcome(false, BackupHelper.reasonFor(ctx.applicationContext, e, reading = true))
                }
                task.finish(out.ok, out.message, out.settingsApplied, out.cancelled)
            }
        }

    }
}

// ============================== Shared simple list screen ==============================

abstract class SimpleListActivity : BaseActivity() {

    protected lateinit var binding: ActivityListBinding
    protected val repo: Repo by lazy { Repo.get(this) }

    abstract fun titleRes(): Int
    abstract fun load()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityListBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.listTitle.setText(titleRes())
        binding.btnBack.setOnClickListener { finish() }
        ThemeUtils.applyFocusHighlightRound(binding.btnBack)
        ThemeUtils.applyButtonFocus(binding.btnAction, binding.btnAction2)
        binding.list.layoutManager = com.shomer.messages.ui.SteadyLinearLayoutManager(this)
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus && ::binding.isInitialized && binding.list.adapter is RowAdapter<*>) {
            for (i in 0 until binding.list.childCount) {
                (binding.list.getChildViewHolder(binding.list.getChildAt(i)) as? RowAdapter.VH)?.press?.clear()
            }
        }
    }

    protected fun setEmpty(empty: Boolean) {
        binding.emptyLabel.visibility = if (empty) View.VISIBLE else View.GONE
    }
}

internal class RowAdapter<T : Any>(
    private val onClick: (T) -> Unit
) : RecyclerView.Adapter<RowAdapter.VH>() {

    private var lines: List<BoundSettingsRow<T>> = emptyList()

    fun submit(list: List<BoundSettingsRow<T>>) {
        lines = list.toList()
        notifyDataSetChanged()
    }

    class VH(val b: ItemSuggestionBinding) : RecyclerView.ViewHolder(b.root) {
        internal val press = PanelSoftkeyPress()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemSuggestionBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        b.root.isFocusable = true
        b.root.background = ThemeUtils.focusFill(parent.context)
        b.root.foreground = ThemeUtils.focusStroke(parent.context)
        return VH(b)
    }

    override fun getItemCount(): Int = lines.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val bound = lines[position]
        holder.press.clear()
        holder.b.suggestionName.text = bound.title
        holder.b.suggestionNumber.text = bound.subtitle
        fun current() = currentBoundSettingsRow(lines, holder.bindingAdapterPosition, bound)
        holder.itemView.setOnClickListener { current()?.let { onClick(it.target) } }
        holder.itemView.onFocusChangeListener = View.OnFocusChangeListener { _, focused ->
            if (!focused) holder.press.clear()
        }
        holder.itemView.setOnKeyListener { view, code, event ->
            if (!Dpad.isOk(code)) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) holder.press.clear()
                return@setOnKeyListener false
            }
            val key = KeypadPressIdentity(code, event.deviceId, event.downTime)
            val available = view.hasFocus() && view.hasWindowFocus() && view.isAttachedToWindow &&
                current() != null
            if (event.action == KeyEvent.ACTION_DOWN) {
                holder.press.down(key, event.repeatCount, available && !event.isCanceled)
            } else if (event.action == KeyEvent.ACTION_UP &&
                holder.press.up(key, event.isCanceled || event.repeatCount != 0, available)) {
                view.performClick()
            }
            true
        }
    }

    override fun onViewDetachedFromWindow(holder: VH) {
        holder.press.clear()
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewRecycled(holder: VH) {
        holder.press.clear()
        holder.itemView.setOnKeyListener(null)
        holder.itemView.setOnClickListener(null)
        holder.itemView.onFocusChangeListener = null
        super.onViewRecycled(holder)
    }
}

// ============================== Keywords ==============================

class KeywordsActivity : SimpleListActivity() {

    private val adapter = RowAdapter<KeywordEntity>(::keywordOptions)

    override fun titleRes(): Int = R.string.keywords_title

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding.list.adapter = adapter
        binding.btnAction.visibility = View.VISIBLE
        binding.btnAction.setText(R.string.add_keyword)
        binding.btnAction.setOnClickListener { addKeyword() }
    }

    override fun load() {
        lifecycleScope.launch {
            val items = repo.db.keywords().all()
            adapter.submit(items.map { BoundSettingsRow(it, it.keyword, keywordSubtitle(it)) })
            setEmpty(items.isEmpty())
        }
    }

    private fun addKeyword() {
        val input = EditText(this)
        DsmsAlertBuilder(this)
            .setTitle(R.string.add_keyword)
            .setView(input)
            .setPositiveButton(R.string.add) { _, _ ->
                val k = input.text?.toString()?.trim().orEmpty()
                if (k.isNotBlank()) {
                    lifecycleScope.launch {
                        repo.db.keywords().insert(KeywordEntity(keyword = k))
                        load()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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
        DsmsAlertBuilder(this)
            .setTitle(k.keyword)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> saveKeyword(k.copy(mode = 0))
                    1 -> saveKeyword(k.copy(mode = 1))
                    2 -> pickNumbers(k, 3)
                    3 -> {
                        // ALLOWED numbers: an exception layered on the current
                        // mode (block-everyone or block-non-contacts stays);
                        // from block-specific mode, block-everyone is the base
                        val base = if (k.mode == 3) 0 else k.mode
                        pickNumbers(k, base)
                    }
                    4 -> saveKeyword(k.copy(caseSensitive = !k.caseSensitive))
                    5 -> confirmRemove(k)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun pickNumbers(k: KeywordEntity, mode: Int) {
        val current = k.numbers.split(',', ';', '\n')
            .map { it.trim() }.filter { it.isNotBlank() }
        com.shomer.messages.ui.NumberListPicker.show(
            this,
            if (mode == 3) R.string.kw_mode_only else R.string.kw_mode_except,
            current
        ) { picked ->
            saveKeyword(k.copy(mode = mode, numbers = picked.joinToString(",")))
        }
    }

    private fun saveKeyword(k: KeywordEntity) {
        lifecycleScope.launch {
            repo.db.keywords().update(k)
            load()
        }
    }

    private fun confirmRemove(k: KeywordEntity) {
        DsmsAlertBuilder(this)
            .setMessage(getString(R.string.remove_keyword_confirm, k.keyword))
            .setPositiveButton(R.string.remove) { _, _ ->
                lifecycleScope.launch { repo.db.keywords().delete(k.id); load() }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}

// ============================== Recycle bin ==============================

class RecycleBinActivity : SimpleListActivity() {

    private var items: List<BinRow> = emptyList()
    private var loadJob: kotlinx.coroutines.Job? = null
    private val adapter = BinAdapter(::rowOptions)

    override fun titleRes(): Int = R.string.bin_title

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding.list.adapter = adapter
        binding.btnAction.visibility = View.VISIBLE
        binding.btnAction.setText(R.string.empty_bin)
        binding.btnAction.isEnabled = false
        binding.btnAction.setOnClickListener { emptyBin() }
    }

    override fun load() {
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val latest = repo.db.messages().binList()
            ensureActive()
            items = latest
            adapter.submitList(latest.map {
                BinItem(it, labelFor(it), getString(R.string.deleted_on, Formatters.listStamp(it.deletedAt)))
            })
            binding.btnAction.isEnabled = latest.isNotEmpty()
            setEmpty(latest.isEmpty())
        }
    }

    private fun labelFor(row: BinRow): String = if (row.body.isNotBlank()) row.body.take(80)
        else listOfNotNull(
            getString(if (row.isMms) R.string.snippet_attachment else R.string.app_name),
            row.address.takeIf { it.isNotBlank() }
        ).joinToString(" · ")

    private fun rowOptions(bound: BinItem) {
        // A focused view can receive CENTER before RecyclerView rebinds it. Never
        // resolve that event by the old position or silently pick another row.
        if (bound.row !in items) return
        lifecycleScope.launch {
            val current = repo.db.messages().byId(bound.row.id)
            if (current?.deletedAt != bound.row.deletedAt) {
                load()
                return@launch
            }
            if (bound.row in items &&
                lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
                hasWindowFocus()
            ) showRowOptions(bound)
        }
    }

    private fun showRowOptions(bound: BinItem) {
        val options = arrayOf(getString(R.string.restore), getString(R.string.delete_forever))
        DsmsAlertBuilder(this)
            .setTitle(bound.label)
            .setItems(options) { _, which ->
                if (bound.row !in items) return@setItems
                when (which) {
                    0 -> lifecycleScope.launch {
                        repo.restoreMessage(bound.row.id, expectedDeletedAt = bound.row.deletedAt)
                        load()
                    }
                    1 -> confirmDelete(bound)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmDelete(bound: BinItem) {
        DsmsAlertBuilder(this)
            .setTitle(R.string.delete_forever)
            .setMessage(getString(R.string.bin_delete_exact_confirm, bound.label, bound.subtitle))
            .setPositiveButton(R.string.delete_forever) { _, _ ->
                lifecycleScope.launch {
                    repo.hardDeleteMessage(bound.row.id, expectedDeletedAt = bound.row.deletedAt)
                    load()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun emptyBin() {
        val confirmedRows = items.toList()
        if (confirmedRows.isEmpty()) return
        DsmsAlertBuilder(this)
            .setMessage(getString(R.string.empty_bin_confirm, confirmedRows.size))
            .setPositiveButton(R.string.empty_bin) { _, _ ->
                lifecycleScope.launch {
                    confirmedRows.forEach {
                        repo.hardDeleteMessage(it.id, expectedDeletedAt = it.deletedAt)
                    }
                    load()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private data class BinItem(val row: BinRow, val label: String, val subtitle: String)

    private class BinAdapter(private val onClick: (BinItem) -> Unit) :
        androidx.recyclerview.widget.ListAdapter<BinItem, RowAdapter.VH>(
            object : androidx.recyclerview.widget.DiffUtil.ItemCallback<BinItem>() {
                override fun areItemsTheSame(old: BinItem, new: BinItem) = old.row.id == new.row.id
                override fun areContentsTheSame(old: BinItem, new: BinItem) = old == new
            }
        ) {
        init { setHasStableIds(true) }

        override fun getItemId(position: Int) = getItem(position).row.id

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowAdapter.VH {
            val b = ItemSuggestionBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            b.root.isFocusable = true
            b.root.background = ThemeUtils.focusFill(parent.context)
            b.root.foreground = ThemeUtils.focusStroke(parent.context)
            return RowAdapter.VH(b)
        }

        override fun onBindViewHolder(holder: RowAdapter.VH, position: Int) {
            val bound = getItem(position)
            holder.b.suggestionName.text = bound.label
            holder.b.suggestionNumber.text = bound.subtitle
            holder.itemView.setOnClickListener { onClick(bound) }
        }

        override fun onViewRecycled(holder: RowAdapter.VH) {
            holder.itemView.setOnClickListener(null)
            super.onViewRecycled(holder)
        }
    }
}

// ============================== Hidden conversations ==============================

class HiddenConversationsActivity : SimpleListActivity() {

    private val adapter = RowAdapter<ConversationEntity>(::rowOptions)

    override fun titleRes(): Int = R.string.hidden_title

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
        binding.list.adapter = adapter
        binding.btnAction.visibility = View.VISIBLE
        binding.btnAction.setText(R.string.menu_search)
        binding.btnAction.setOnClickListener {
            startActivity(Intent(this, com.shomer.messages.ui.SearchActivity::class.java)
                .putExtra(com.shomer.messages.ui.SearchActivity.EXTRA_HIDDEN_ONLY, true))
        }
    }

    override fun load() {
        lifecycleScope.launch {
            val items = com.shomer.messages.data.NotesChat.filterOff(this@HiddenConversationsActivity, repo.db.conversations().hiddenList())
            adapter.submit(items.map { BoundSettingsRow(it, it.displayTitle(), it.snippet.take(80)) })
            setEmpty(items.isEmpty())
        }
    }

    private fun rowOptions(c: ConversationEntity) {
        val options = arrayOf(getString(R.string.open), getString(R.string.unhide))
        DsmsAlertBuilder(this)
            .setTitle(c.displayTitle())
            .setItems(options) { _, which ->
                when (which) {
                    0 -> startActivity(Intent(this, ThreadActivity::class.java)
                        .putExtra(ThreadActivity.EXTRA_CONVO_ID, c.id)
                        .putExtra(com.shomer.messages.ui.ConversationPrivacy.EXTRA_SECURE_SOURCE, true))
                    1 -> lifecycleScope.launch {
                        repo.setConvoHidden(c.id, false)
                        load()
                    }
                }
            }
            .show()
    }
}

// ============================== Blocked messages ==============================

class BlockedMessagesActivity : SimpleListActivity() {

    private val adapter = RowAdapter<BinRow>(::rowOptions)

    override fun titleRes(): Int = R.string.blocked_title

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding.list.adapter = adapter
    }

    override fun load() {
        lifecycleScope.launch {
            val items = repo.db.messages().blockedList()
            adapter.submit(items.map {
                BoundSettingsRow(it, it.body.take(80), it.address + "  \u00B7  " + Formatters.listStamp(it.date))
            })
            setEmpty(items.isEmpty())
        }
    }

    private fun rowOptions(row: BinRow) {
        val options = arrayOf(
            getString(R.string.view_message),
            getString(R.string.restore),
            getString(R.string.delete)
        )
        DsmsAlertBuilder(this)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> DsmsAlertBuilder(this)
                        .setTitle(row.address + "  \u00B7  " + Formatters.listStamp(row.date))
                        .setMessage(row.body.ifBlank { getString(R.string.attach_vcard) })
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                    else -> lifecycleScope.launch {
                        if (which == 1) {
                            repo.db.messages().unblock(row.id)
                            repo.refreshConversation(row.convoId)
                            ChangeBus.ping()
                        } else {
                            repo.deleteMessage(row.id)
                        }
                        load()
                    }
                }
            }
            .show()
    }
}

// ============================== Softkey capture ==============================

/**
 * D-Mail-style sequential setup: press LEFT, press RIGHT, then Save.
 * Regular keys (D-pad, numbers, letters, call keys, volume...) are rejected so a
 * mis-press can't hijack normal navigation. Shown once on first run (skippable)
 * and available any time from Settings.
 */
class SoftkeyConfigActivity : BaseActivity() {

    companion object {
        const val EXTRA_ONBOARDING = "onboarding"

        // keycodes that must never be mapped as softkeys
        private val BLOCKED_KEYS: Set<Int> = buildSet {
            addAll(
                listOf(
                    KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_BACK,
                    KeyEvent.KEYCODE_CALL, KeyEvent.KEYCODE_ENDCALL,
                    KeyEvent.KEYCODE_STAR, KeyEvent.KEYCODE_POUND,
                    KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN,
                    KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_CAMERA,
                    KeyEvent.KEYCODE_CLEAR, KeyEvent.KEYCODE_DEL,
                    KeyEvent.KEYCODE_SPACE,
                    KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_SYM,
                    KeyEvent.KEYCODE_HEADSETHOOK,
                    KeyEvent.KEYCODE_COMMA, KeyEvent.KEYCODE_PERIOD,
                    KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT,
                    KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT
                )
            )
            addAll(KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9)   // number pad
            addAll(KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z)   // letters
        }
    }

    private enum class Step { LEFT, RIGHT, CONFIRM }

    private var step = Step.LEFT
    private var capturedLeft = -1
    private var capturedRight = -1
    private var onboarding = false
    private var lastSeenCode = -1
    private lateinit var binding: ActivityListBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityListBinding.inflate(layoutInflater)
        setContentView(binding.root)
        onboarding = intent.getBooleanExtra(EXTRA_ONBOARDING, false)
        binding.listTitle.setText(R.string.softkey_config_title)
        binding.btnBack.setOnClickListener { finishFlow(save = false) }
        ThemeUtils.applyFocusHighlightRound(binding.btnBack)
        ThemeUtils.applyButtonFocus(binding.btnAction, binding.btnAction2)
        binding.list.visibility = View.GONE
        binding.emptyLabel.visibility = View.VISIBLE
        binding.btnAction.visibility = View.VISIBLE
        binding.btnAction2.visibility = View.VISIBLE
        render()
    }

    private fun render() {
        when (step) {
            Step.LEFT -> {
                binding.emptyLabel.text = getString(R.string.press_left_softkey) +
                    lastSeenLine() + "\n\n" + getString(R.string.softkey_trouble_hint)
                binding.btnAction.setText(R.string.skip)
                binding.btnAction.setOnClickListener { finishFlow(save = false) }
                binding.btnAction2.visibility = View.VISIBLE
                binding.btnAction2.setText(R.string.enter_code_manually)
                binding.btnAction2.setOnClickListener { manualCodeDialog() }
            }
            Step.RIGHT -> {
                binding.emptyLabel.text = getString(R.string.press_right_softkey) + lastSeenLine()
                binding.btnAction.setText(R.string.start_over)
                binding.btnAction.setOnClickListener { restart() }
                binding.btnAction2.visibility = View.VISIBLE
                binding.btnAction2.setText(R.string.enter_code_manually)
                binding.btnAction2.setOnClickListener { manualCodeDialog() }
            }
            Step.CONFIRM -> {
                binding.emptyLabel.text =
                    getString(R.string.softkey_captured_both, capturedLeft, capturedRight)
                binding.btnAction.setText(R.string.save)
                binding.btnAction.setOnClickListener { finishFlow(save = true) }
                binding.btnAction2.visibility = View.VISIBLE
                binding.btnAction2.setText(R.string.start_over)
                binding.btnAction2.setOnClickListener { restart() }
                binding.btnAction.requestFocus()
            }
        }
    }

    /** Shows the code of the last key press, even rejected ones — this is how a
     *  user (or someone helping them over adb) can identify an unusual softkey. */
    private fun lastSeenLine(): String =
        if (lastSeenCode > 0) "\n\n" + getString(R.string.last_key_seen, lastSeenCode) else ""

    /** For phones whose softkeys aren't delivered normally: type the key code in. */
    private fun manualCodeDialog() {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = getString(R.string.code_short_hint)
        }
        DsmsAlertBuilder(this)
            .setTitle(R.string.enter_code_manually)
            .setView(com.shomer.messages.ui.Dialogs.inputPanel(this, input, getString(R.string.key_code_hint)))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val code = input.text?.toString()?.toIntOrNull() ?: return@setPositiveButton
                if (!SoftkeyCapturePolicy.canCapture(code, BLOCKED_KEYS)) {
                    com.shomer.messages.ui.DsmsToast.makeText(this, R.string.not_a_softkey, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                acceptCode(code)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun acceptCode(code: Int) {
        when (step) {
            Step.LEFT -> {
                capturedLeft = code
                step = Step.RIGHT
                render()
            }
            Step.RIGHT -> {
                if (code == capturedLeft) {
                    com.shomer.messages.ui.DsmsToast.makeText(this, R.string.same_key_twice, Toast.LENGTH_SHORT).show()
                } else {
                    capturedRight = code
                    step = Step.CONFIRM
                    render()
                }
            }
            else -> {}
        }
    }

    private fun restart() {
        capturedLeft = -1
        capturedRight = -1
        step = Step.LEFT
        render()
    }

    private fun finishFlow(save: Boolean) {
        if (save && capturedLeft > 0 && capturedRight > 0) {
            prefs.softkeyLeftCode = capturedLeft
            prefs.softkeyRightCode = capturedRight
            prefs.softkeysMapped = true
            com.shomer.messages.ui.DsmsToast.makeText(this, R.string.softkeys_saved, Toast.LENGTH_SHORT).show()
        }
        if (onboarding) prefs.softkeySetupDone = true
        finish()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (step == Step.CONFIRM) return super.dispatchKeyEvent(event)
        if (event.action != KeyEvent.ACTION_DOWN) {
            // swallow the UP of a captured key
            return if (event.keyCode == capturedLeft || event.keyCode == capturedRight)
                true else super.dispatchKeyEvent(event)
        }
        val code = event.keyCode
        when (SoftkeyCapturePolicy.physicalDown(code, event.repeatCount, event.isCanceled, BLOCKED_KEYS)) {
            SoftkeyCapturePolicy.Result.BACK -> {
                finishFlow(save = false)
                return true
            }
            SoftkeyCapturePolicy.Result.NAVIGATION -> return super.dispatchKeyEvent(event)
            SoftkeyCapturePolicy.Result.IGNORE -> return true
            SoftkeyCapturePolicy.Result.REJECT, SoftkeyCapturePolicy.Result.CAPTURE -> {
                lastSeenCode = code
                render()
            }
        }
        if (!SoftkeyCapturePolicy.canCapture(code, BLOCKED_KEYS)) {
            DsmsToast.makeText(this, R.string.not_a_softkey, Toast.LENGTH_SHORT).show()
            return true
        }
        acceptCode(code)
        return true
    }
}


/** The repo the About screen links to: upstream NovaLox. */
internal fun aboutRepo(): String = "theOnionsAreWatching/NovaLox"
