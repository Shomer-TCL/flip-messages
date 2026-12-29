package com.shomer.messages.util

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager

class Prefs(context: Context) {
    private val appContext: Context = context.applicationContext
    val sp: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)

    init {
        // Shomer blue for installs from before the Shomer look. The user can pick another after.
        if (!sp.getBoolean("shomer_modern_applied", false)) {
            sp.edit().putString("theme", "system").putString("accent", "shomer")
                .putBoolean("shomer_modern_applied", true).apply()
        }
        // Once: up to 0.1.5 the app itself stored "shomer" at first start, so that value says
        // nothing about a choice; it becomes Follow system. Any other stored theme was picked
        // and stays, and so does Shomer Dark when it is picked from now on.
        if (!sp.getBoolean("theme_follow_applied", false)) {
            val stored = sp.getString("theme", null)
            sp.edit().putBoolean("theme_follow_applied", true).apply {
                if (stored == null || stored == "shomer") putString("theme", "system")
            }.apply()
        }
    }

    // ---- first run / import ----
    var importDone: Boolean
        get() = sp.getBoolean("import_done", false)
        set(v) = sp.edit().putBoolean("import_done", v).apply()
    /** Set by the database when a schema change wiped its tables; cleared after the quiet re-import. */
    var dbRebuilt: Boolean
        get() = sp.getBoolean(KEY_DB_REBUILT, false)
        set(v) = sp.edit().putBoolean(KEY_DB_REBUILT, v).apply()
    var permissionsAsked: Boolean
        get() = sp.getBoolean("permissions_asked", false)
        set(v) = sp.edit().putBoolean("permissions_asked", v).apply()
    var batteryPromptShown: Boolean
        get() = sp.getBoolean("battery_prompt_shown", false)
        set(v) = sp.edit().putBoolean("battery_prompt_shown", v).apply()
    var softkeySetupDone: Boolean
        get() = sp.getBoolean("softkey_setup_done", false)
        set(v) = sp.edit().putBoolean("softkey_setup_done", v).apply()
    /** "Note to self" chat shown (default OFF) */
    val notesEnabled: Boolean get() = sp.getBoolean("notes_chat", false)
    var learnedOwnNumbers: Set<String>
        get() = (sp.getString("learned_own_numbers", "") ?: "")
            .split(",").filter { it.isNotBlank() }.toSet()
        set(v) = sp.edit().putString("learned_own_numbers", v.joinToString(",")).apply()
    fun chatBg(convoId: Long): String {
        if (convoId == -1L) return sp.getString("chat_bg_all", "") ?: ""
        val own = sp.getString("chat_bg_$convoId", null)
        // a thread with no setting of its own inherits the app-wide default
        if (own != null) return own
        return sp.getString("chat_bg_all", "") ?: ""
    }
    /** This conversation's OWN background value, or null if it inherits. */
    fun chatBgOwn(convoId: Long): String? = sp.getString("chat_bg_$convoId", null)

    fun setChatBg(convoId: Long, v: String) {
        val key = if (convoId == -1L) "chat_bg_all" else "chat_bg_$convoId"
        sp.edit().putString(key, v).apply()
        // read back AFTER writing: a value that doesn't persist is caught here
        ThemeDebug.logWrite(appContext, key, v)
    }
    val autoDownloadMms: Boolean
        get() = sp.getBoolean("auto_download_mms", true)
    val appZoom: Float
        // default = real 0.9, labelled "100%"
        get() = ZoomSteps.snapZoom(sp.getString("app_zoom", "0.9")).toFloat()
    var defaultTone: String
        get() = sp.getString("default_tone", "") ?: ""
        set(v) = sp.edit().putString("default_tone", v).apply()
    /** Tri-state vibrate: "always" / "vibrate_only" (only when the phone is in
     *  vibrate mode) / "never". Migrates the old on/off setting. */
    val vibrateMode: String
        get() = sp.getString("vibrate_mode", null)
            ?: if (sp.getBoolean("vibrate", true)) "always" else "never"

    fun shouldVibrate(context: android.content.Context): Boolean = when (vibrateMode) {
        "never" -> false
        "vibrate_only" -> {
            val am = context.getSystemService(android.content.Context.AUDIO_SERVICE)
                as android.media.AudioManager
            am.ringerMode == android.media.AudioManager.RINGER_MODE_VIBRATE
        }
        else -> true
    }

    /** Waveform for new-message alerts. "default" keeps today's buzz. */
    val vibratePattern: String
        get() = VibrationPattern.normalize(
            sp.getString(VibrationPattern.KEY, VibrationPattern.DEFAULT)
        )

    var softkeysMapped: Boolean
        get() = sp.getBoolean("softkeys_mapped", false)
        set(v) = sp.edit().putBoolean("softkeys_mapped", v).apply()

    // ---- appearance ----
    // system / light / dark
    // Canonical aliases also migrate old settings restored from a backup, without
    // losing the user's light/dark choice or changing their independent accent.
    val theme: String get() = when (val saved = sp.getString("theme", "system")) {
        "black", "midnight" -> "graphite"
        "forest" -> "dusk"
        "paper" -> "linen"
        "system", "light", "dark", "graphite", "dusk", "linen", "shomer" -> saved!!
        else -> "system"
    }
    // dark-theme chat background: "default" = plain dark, "same" = reuse the
    // light-theme background, "#RRGGBB" = a color chosen for dark specifically
    var darkChatBg: String
        get() = sp.getString("dark_chat_bg", "default") ?: "default"
        set(v) {
            sp.edit().putString("dark_chat_bg", v).apply()
            ThemeDebug.logWrite(appContext, "dark_chat_bg", v)
        }
    val accent: String get() = sp.getString("accent", "shomer") ?: "shomer"
    val msgTextSp: Float get() = (sp.getString("msg_text_size", "16") ?: "16").toFloatOrNull() ?: 16f
    // media thumbnail max edge (dp); smaller default than the old 220
    val thumbMaxDp: Int get() = (sp.getString("thumb_max", "160") ?: "160").toIntOrNull() ?: 160
    // color incoming bubbles too (not just sent)
    val colorIncoming: Boolean get() = sp.getBoolean("color_incoming", false)
    // color own bubbles at all (light theme); off = neutral sent bubbles
    val sentColored: Boolean get() = sp.getBoolean("sent_colored", true)
    // auto-delete: keep only the most recent N per conversation (0 = off)
    var autoDeleteOld: Boolean
        get() = sp.getBoolean("auto_delete_old", false)
        set(v) { sp.edit().putBoolean("auto_delete_old", v).apply() }
    var autoDeleteKeep: Int
        get() = (sp.getString("auto_delete_keep", "1000") ?: "1000").toIntOrNull() ?: 1000
        set(v) { sp.edit().putString("auto_delete_keep", v.toString()).apply() }
    // in group chats, give each sender a distinct bubble color
    val groupMemberColors: Boolean get() = sp.getBoolean("group_member_colors", false)
    val timeTextSp: Float get() = (sp.getString("time_text_size", "11") ?: "11").toFloatOrNull() ?: 11f
    // compact / comfortable / spacious
    val listDensity: String get() = sp.getString("list_density", "comfortable") ?: "comfortable"
    val fontScale: Float get() = (sp.getString("ui_scale", "1.0") ?: "1.0").toFloatOrNull() ?: 1f
    val focusStrokeDp: Int get() = (sp.getString("focus_stroke", "2") ?: "2").toIntOrNull() ?: 2
    // bubble / accentbar / plain
    val messageStyle: String get() = sp.getString("message_style", "bubble") ?: "bubble"
    // auto / ltr / rtl
    val layoutDirection: String get() = sp.getString("layout_direction", "auto") ?: "auto"

    // ---- behavior ----
    val showSearchBar: Boolean get() = sp.getBoolean("show_search_bar", false)
    // Our own blocked-number list. The system BlockedNumberProvider is the
    // primary store, but it refuses inserts on some ROMs / secondary users —
    // this keeps blocking working there.
    // ---- whitelist / blacklist of chats (never the phone's blocked numbers) ----
    var chatFilterMode: String
        get() = (sp.getString("chat_filter_mode", ChatFilter.OFF) ?: ChatFilter.OFF)
            .takeIf { it in ChatFilter.MODES } ?: ChatFilter.OFF
        set(v) = sp.edit().putString("chat_filter_mode", v).apply()
    var chatWhitelist: Set<String>
        get() = sp.getStringSet("chat_whitelist", emptySet())?.toSet() ?: emptySet()
        set(v) = sp.edit().putStringSet("chat_whitelist", v).apply()
    var chatBlacklist: Set<String>
        get() = sp.getStringSet("chat_blacklist", emptySet())?.toSet() ?: emptySet()
        set(v) = sp.edit().putStringSet("chat_blacklist", v).apply()
    var chatFilterCodes: Boolean
        get() = sp.getBoolean("chat_filter_codes", true)
        set(v) = sp.edit().putBoolean("chat_filter_codes", v).apply()
    var chatFilterContacts: Boolean
        get() = sp.getBoolean("chat_filter_contacts", false)
        set(v) = sp.edit().putBoolean("chat_filter_contacts", v).apply()
    /** Chats already asked about "replies go to Filtered chats". Not part of a backup. */
    var chatFilterAsked: Set<String>
        get() = sp.getStringSet("chat_filter_asked", emptySet())?.toSet() ?: emptySet()
        set(v) = sp.edit().putStringSet("chat_filter_asked", v).apply()

    var blockedNumbers: Set<String>
        get() = sp.getStringSet("blocked_numbers", emptySet()) ?: emptySet()
        set(v) { sp.edit().putStringSet("blocked_numbers", v).apply() }

    val deliveryReports: Boolean get() = sp.getBoolean("delivery_reports", true)
    // OFF by default on purpose: requesting read reports makes some carriers
    // deliver the recipient's read-rec PDU back as an ordinary MMS, i.e.
    // phantom duplicate messages. Opt-in, with that warning in Settings.
    val requestReadReports: Boolean get() = sp.getBoolean("request_read_reports", false)
    // answer other people's read-report requests when the user reads
    val respondReadReports: Boolean get() = sp.getBoolean("respond_read_reports_opt_in", false)
    // center D-pad key = Send while the cursor is in the message box
    val sendOnLeft: Boolean get() = sp.getBoolean("send_on_left", false)
    val saveToSd: Boolean get() = sp.getBoolean("save_to_sd", false)
    /** Chats with unread messages sit at the top (under pinned) until read. */
    val unreadOnTop: Boolean get() = sp.getBoolean("unread_on_top", true)
    var learnedNumbersReset: Boolean
        get() = sp.getBoolean("learned_numbers_reset_v99", false)
        set(v) = sp.edit().putBoolean("learned_numbers_reset_v99", v).apply()
    // typed digits in the recipient box also match names by keypad letters
    val t9ContactMatch: Boolean get() = sp.getBoolean("t9_contact_match", true)
    internal data class StoredDraft(
        val text: String,
        val attachments: String,
        val start: Int,
        val end: Int,
        val generation: Long,
        val recipients: String?,
        val recipientQuery: String,
        val groupMode: Int?
    ) {
        val hasContent: Boolean get() = text.isNotEmpty() || attachments.isNotEmpty() ||
            !recipients.isNullOrEmpty() || recipientQuery.isNotEmpty()
    }

    internal fun storedDraft(convoId: Long): StoredDraft = synchronized(draftGuard) {
        val text = sp.getString("draft_$convoId", "").orEmpty()
        val start = sp.getInt("draft_start_$convoId", text.length).coerceIn(0, text.length)
        val end = sp.getInt("draft_end_$convoId", start).coerceIn(0, text.length)
        StoredDraft(text, sp.getString("draft_att_$convoId", "").orEmpty(), start, end,
            sp.getLong("draft_generation_$convoId", 0L),
            sp.getString("draft_recipients_$convoId", null),
            sp.getString("draft_recipient_query_$convoId", "").orEmpty(),
            sp.getInt("draft_group_mode_$convoId", -1).takeIf { it >= 0 })
    }

    internal fun pendingThreadShare(id: Long): String? = synchronized(draftGuard) {
        sp.getString("thread_share_$id", null)
    }

    /** At most one pending share per destination. Never replace a previous delivery. */
    internal fun stageThreadShare(id: Long, payload: String): Boolean = synchronized(draftGuard) {
        val key = "thread_share_$id"
        if (sp.contains(key) || sp.all.keys.count { it.startsWith("thread_share_") } >= 4) return@synchronized false
        if (sp.edit().putString(key, payload).commit()) true
        else { sp.edit().remove(key).commit(); false }
    }

    internal fun clearThreadShare(id: Long, expected: String): Boolean = synchronized(draftGuard) {
        val key = "thread_share_$id"
        if (sp.getString(key, null) != expected) return@synchronized false
        if (sp.edit().remove(key).commit()) true
        else { sp.edit().putString(key, expected).commit(); false }
    }

    /** Commit ownership and the draft in the same write. Reopening cannot insert a second copy. */
    internal fun adoptThreadShare(
        id: Long, expected: String, generation: Long, text: String, attachments: String
    ): Long? = synchronized(draftGuard) {
        val key = "thread_share_$id"
        val old = storedDraft(id)
        if (sp.getString(key, null) != expected || old.generation != generation || old.hasContent) return@synchronized null
        val next = generation + 1
        val editor = sp.edit().remove(key).putLong("draft_generation_$id", next)
            .putString("draft_$id", text).putString("draft_att_$id", attachments)
            .putInt("draft_start_$id", text.length).putInt("draft_end_$id", text.length)
        if (editor.commit()) next else {
            sp.edit().putString(key, expected).putLong("draft_generation_$id", generation)
                .putString("draft_$id", old.text).putString("draft_att_$id", old.attachments)
                .putInt("draft_start_$id", old.start).putInt("draft_end_$id", old.end).commit()
            null
        }
    }

    internal fun isThreadShareStaged(token: String): Boolean = synchronized(draftGuard) {
        sp.all.any { (k, v) -> k.startsWith("thread_share_") && v is String &&
            v.startsWith(token + ":") }
    }

    /** The compression cleanup may act only while no stored draft names the exact file. */
    internal fun ifNoDraftPartReference(path: String, action: () -> Boolean): Boolean =
        synchronized(draftGuard) {
            val referenced = sp.all.any { (key, value) ->
                key.startsWith("draft_att_") && value is String &&
                    value.lineSequence().any { it.substringBefore('\u0001') == path }
            }
            !referenced && action()
        }

    fun draft(convoId: Long): String = storedDraft(convoId).text
    fun draftAttachments(convoId: Long): String = storedDraft(convoId).attachments

    internal fun saveDraftSnapshot(
        convoId: Long, generation: Long, text: String, attachments: String, start: Int, end: Int,
        recipients: String? = null, recipientQuery: String = "", groupMode: Int? = null,
        expected: StoredDraft? = null,
    ): Boolean = synchronized(draftGuard) {
        val current = storedDraft(convoId)
        if (current.generation != generation || expected != null && current != expected) return@synchronized false
        sp.edit().putString("draft_$convoId", text).putString("draft_att_$convoId", attachments)
            .putInt("draft_start_$convoId", start.coerceIn(0, text.length))
            .putInt("draft_end_$convoId", end.coerceIn(0, text.length))
            .apply {
                if (recipients != null) {
                    putString("draft_recipients_$convoId", recipients)
                    putString("draft_recipient_query_$convoId", recipientQuery)
                    if (groupMode != null) putInt("draft_group_mode_$convoId", groupMode)
                }
            }.apply()
        true
    }

    /** Import can only occupy an empty slot. Bump its generation so a composer
     * that opened before the restore cannot overwrite the newly restored draft. */
    internal enum class DraftInstall { INSTALLED, KEPT_LOCAL, WRITE_FAILED }

    internal fun installDraftIfEmpty(
        convoId: Long, text: String, attachments: String, start: Int, end: Int,
        recipients: String?, recipientQuery: String, groupMode: Int?, durable: Boolean = false
    ): Boolean = installDraftResult(convoId, text, attachments, start, end, recipients,
        recipientQuery, groupMode, durable) == DraftInstall.INSTALLED

    internal fun installDraftResult(
        convoId: Long, text: String, attachments: String, start: Int, end: Int,
        recipients: String?, recipientQuery: String, groupMode: Int?, durable: Boolean
    ): DraftInstall = synchronized(draftGuard) {
        val current = storedDraft(convoId)
        if (current.hasContent) return@synchronized DraftInstall.KEPT_LOCAL
        val editor = sp.edit().putLong("draft_generation_$convoId", current.generation + 1L)
            .putString("draft_$convoId", text).putString("draft_att_$convoId", attachments)
            .putInt("draft_start_$convoId", start.coerceIn(0, text.length))
            .putInt("draft_end_$convoId", end.coerceIn(0, text.length))
            .putString("draft_recipients_$convoId", recipients)
            .putString("draft_recipient_query_$convoId", recipientQuery)
            .putInt("draft_group_mode_$convoId", groupMode ?: -1)
        if (!durable) {
            editor.apply()
            DraftInstall.INSTALLED
        } else if (editor.commit()) DraftInstall.INSTALLED
        else {
            // Failed commit changes SharedPreferences' in-memory map before
            // returning false. Restore the prior empty slot under the same lock.
            sp.edit().putLong("draft_generation_$convoId", current.generation)
                .putString("draft_$convoId", current.text)
                .putString("draft_att_$convoId", current.attachments)
                .putInt("draft_start_$convoId", current.start)
                .putInt("draft_end_$convoId", current.end)
                .putString("draft_recipients_$convoId", current.recipients)
                .putString("draft_recipient_query_$convoId", current.recipientQuery)
                .putInt("draft_group_mode_$convoId", current.groupMode ?: -1).commit()
            DraftInstall.WRITE_FAILED
        }
    }

    /** Invalidate open composers after an explicit deletion or successful send. */
    internal fun invalidateDraft(convoId: Long, expectedGeneration: Long? = null): Boolean = synchronized(draftGuard) {
        val current = storedDraft(convoId)
        if (expectedGeneration != null && current.generation != expectedGeneration) return@synchronized false
        val next = current.generation + 1L
        sp.edit().remove("draft_$convoId").remove("draft_att_$convoId")
            .remove("draft_start_$convoId").remove("draft_end_$convoId")
            .remove("draft_recipients_$convoId").remove("draft_recipient_query_$convoId")
            .remove("draft_group_mode_$convoId")
            .putLong("draft_generation_$convoId", next).apply()
        true
    }

    /**
     * Publish the exact editor buffer and its receipt marker in one commit. The
     * caller already owns the live generation and the private journal; a
     * changed shared snapshot is not ours to replace.
     */
    internal fun pinComposeDraft(id: Long, expected: StoredDraft, token: String,
                                 submitted: StoredDraft): Boolean = synchronized(draftGuard) {
        val old = storedDraft(id)
        val origin = sp.getString("draft_admission_origin_$id", null)
        if (old.generation != submitted.generation || old.generation != expected.generation ||
            old != expected || origin?.startsWith("pin:") == true && origin != "pin:$token") return@synchronized false
        commitRecoveredComposeDraft(id, submitted, "pin:$token", old)
    }

    /** Thread editor compare-and-set; a pinned submission is never ordinary editable ownership. */
    internal fun saveThreadDraft(id: Long, expected: StoredDraft, next: StoredDraft, durable: Boolean): Boolean = synchronized(draftGuard) {
        val old = storedDraft(id)
        if (old != expected || next.generation != old.generation ||
            sp.getString("draft_admission_origin_$id", null)?.startsWith("pin:") == true) return@synchronized false
        if (durable) commitRecoveredComposeDraft(id, next, null, old)
        else saveDraftSnapshot(id, old.generation, next.text, next.attachments, next.start, next.end, expected = old)
    }

    /** The durable receipt retires only the exact pinned thread buffer. */
    internal fun disposeAcceptedThreadDraft(id: Long, generation: Long, token: String,
                                            text: String, attachments: String): Boolean = synchronized(draftGuard) {
        val old = storedDraft(id)
        if (old.generation > generation) return@synchronized true
        if (old.generation != generation || generation == Long.MAX_VALUE ||
            sp.getString("draft_admission_origin_$id", null) != "pin:$token" ||
            old.text != text || old.attachments != attachments) return@synchronized false
        commitRecoveredComposeDraft(id, StoredDraft("", "", 0, 0, generation + 1, null, "", null), null, old)
    }

    /** A committed send retires its old generation, never another editor's changed payload. */
    internal fun disposeAcceptedComposeDraft(id: Long, generation: Long, token: String, text: String,
                                             attachments: String, recipients: String, mode: Int): Boolean = synchronized(draftGuard) {
        val old = storedDraft(id)
        if (old.generation > generation) {
            return@synchronized sp.edit().putLong("draft_generation_$id", old.generation).commit()
        }
        if (old.generation != generation || generation == Long.MAX_VALUE ||
            sp.getString("draft_admission_origin_$id", null) != "pin:$token") return@synchronized false
        val matches = old.text == text && old.attachments == attachments && old.recipients == recipients &&
            old.recipientQuery.isEmpty() && old.groupMode == mode
        val next = if (!old.hasContent || matches)
            StoredDraft("", "", 0, 0, generation + 1, null, "", null)
        else old.copy(generation = generation + 1)
        commitRecoveredComposeDraft(id, next, null, old)
    }

    /** Move a known rejected private draft into durable editable ownership, without replacing another draft. */
    internal fun recoverRejectedComposeDraft(id: Long, token: String, state: StoredDraft,
                                             existingGeneration: Long? = null): Long? =
        synchronized(draftGuard) {
            val old = storedDraft(id)
            val key = "draft_admission_origin_$id"
            val origin = sp.getString(key, null)
            if (origin == "recovered:$token" && old.copy(generation = state.generation) == state)
                return@synchronized old.generation
            val matchesOwnedDraft = old.generation == existingGeneration && origin == "pin:$token" &&
                old.text == state.text && old.attachments == state.attachments &&
                old.recipients == state.recipients && old.recipientQuery == state.recipientQuery &&
                old.groupMode == state.groupMode
            if (old.generation == Long.MAX_VALUE || old.hasContent && !matchesOwnedDraft)
                return@synchronized null
            val next = state.copy(generation = old.generation + 1)
            if (commitRecoveredComposeDraft(id, next, "recovered:$token", old)) next.generation else null
        }

    internal fun isRecoveredComposeDraft(id: Long, token: String): Boolean = synchronized(draftGuard) {
        sp.getString("draft_admission_origin_$id", null) == "recovered:$token"
    }

    internal fun releaseRejectedComposePin(id: Long, generation: Long, token: String): Boolean =
        synchronized(draftGuard) {
            val current = storedDraft(id)
            if (current.generation != generation ||
                sp.getString("draft_admission_origin_$id", null) != "pin:$token") return@synchronized true
            commitRecoveredComposeDraft(id, current, null, current)
        }

    private fun commitRecoveredComposeDraft(
        id: Long, next: StoredDraft, token: String?, old: StoredDraft
    ): Boolean {
        val key = "draft_admission_origin_$id"
        val oldToken = sp.getString(key, null)
        fun write(draft: StoredDraft, origin: String?) = sp.edit()
            .putLong("draft_generation_$id", draft.generation)
            .putString("draft_$id", draft.text).putString("draft_att_$id", draft.attachments)
            .putInt("draft_start_$id", draft.start).putInt("draft_end_$id", draft.end)
            .putString("draft_recipients_$id", draft.recipients)
            .putString("draft_recipient_query_$id", draft.recipientQuery)
            .putInt("draft_group_mode_$id", draft.groupMode ?: -1)
            .putString(key, origin).commit()
        if (write(next, token)) return true
        // Failed commit also changes SharedPreferences' in-memory map.
        write(old, oldToken)
        return false
    }

    fun setDraft(convoId: Long, value: String) = synchronized(draftGuard) {
        val current = storedDraft(convoId)
        saveDraftSnapshot(convoId, current.generation, value, current.attachments, value.length, value.length)
    }

    // "tid:messageId" pairs for telephony rows that are broadcast copies —
    // machinery of the broadcast illusion, not real 1:1 messages
    var broadcastCopyMap: String
        get() = sp.getString("broadcast_copy_map", "") ?: ""
        set(v) { sp.edit().putString("broadcast_copy_map", v).apply() }
    val respondToDeliveryRequests: Boolean get() = sp.getBoolean("respond_delivery", true)
    /** "single" (one aggregated notification, default) or "per_convo". */
    val notifMode: String get() = sp.getString("notif_mode", "single") ?: "single"
    // migration: the old "keep until conversation opened" toggle maps to
    // clearing on conversation open
    val notifClearMode: String
        get() {
            val v = sp.getString("notif_clear_mode", null)
            if (v != null) return v
            return if (sp.getBoolean("notif_persist", false)) "conversation" else "app"
        }
    val softkeysFocusable: Boolean get() = sp.getBoolean("softkeys_focusable", false)
    /** Spoof the MMS User-Agent + UAProf so Verizon's MMSC treats us as a
     *  modern handset and stops transcoding audio to QCELP / over-compressing
     *  images. Off by default; the value is the device model token. */
    /** Container/codec for in-app voice notes: "m4a" (AAC, what modern
     *  handsets send), "3gp" (AMR in a 3GPP container) or "amr" (raw AMR).
     *  Raw AMR is what Verizon's MMSC most eagerly transcodes to QCELP. */
    val voiceFormat: String get() = sp.getString("voice_format", "m4a") ?: "m4a"
    /** Image compression for MMS: original | large | medium | small. */
    val imageCompress: String get() = sp.getString("image_compress", "large") ?: "large"
    // play voice notes through the earpiece (like a call) instead of the speaker
    var voiceEarpiece: Boolean
        get() = sp.getBoolean("voice_earpiece", false)
        set(v) { sp.edit().putBoolean("voice_earpiece", v).apply() }
    // 0.9.52: the boolean spoof switch became a profile picker. Migration:
    // an existing explicit OFF carries over; everything else starts on the
    // carrier identity (the previous behavior).
    val mmsClientProfile: String
        get() {
            val v = sp.getString("mms_client_profile", null)
            if (v != null) return v
            return if (sp.getBoolean("mms_ua_spoof", true)) "carrier" else "off"
        }
    val mmsCustomUa: String
        get() = sp.getString("mms_custom_ua", "") ?: ""
    val mmsCustomUaProf: String
        get() = sp.getString("mms_custom_uaprof", "") ?: ""
    var phantomsPurged: Boolean
        get() = sp.getBoolean("phantoms_purged", false)
        set(v) { sp.edit().putBoolean("phantoms_purged", v).apply() }
    var snippetWordsFixed: Boolean
        get() = sp.getBoolean("snippet_words_fixed", false)
        set(v) { sp.edit().putBoolean("snippet_words_fixed", v).apply() }
    var sentColor: String
        get() = sp.getString("sent_color", "") ?: ""
        set(v) { sp.edit().putString("sent_color", v).apply() }
    var incomingColor: String
        get() = sp.getString("incoming_color", "") ?: ""
        set(v) { sp.edit().putString("incoming_color", v).apply() }
    var wasDefaultSms: Boolean
        get() = sp.getBoolean("was_default_sms", false)
        set(v) { sp.edit().putBoolean("was_default_sms", v).apply() }
    // broadcast / group_mms : default for NEW group conversations
    val defaultGroupMode: String get() = sp.getString("default_group_mode", "group_mms") ?: "group_mms"
    // auto / ask / never
    val linkOpening: String get() = sp.getString("link_opening", "ask") ?: "ask"
    val composeMaxLines: Int get() = (sp.getString("compose_max_lines", "4") ?: "4").toIntOrNull() ?: 4
    // recent / unread / alpha / oldest
    var sortMode: String
        get() = sp.getString("sort_mode", "recent") ?: "recent"
        set(v) = sp.edit().putString("sort_mode", v).apply()
    // all / unread / unknown / groups
    var filterMode: String
        get() = sp.getString("filter_mode", "all") ?: "all"
        set(v) = sp.edit().putString("filter_mode", v).apply()

    // ---- recycle bin ----
    // days: 0 = keep until manually emptied
    val binRetentionDays: Int get() = (sp.getString("bin_retention", "30") ?: "30").toIntOrNull() ?: 30

    // ---- softkeys ----
    // auto / always / never
    val softkeyMode: String get() = sp.getString("softkey_mode", "auto") ?: "auto"
    /** "Touch screen phone" softkey mode: no bar, softkeys inert, keyboard
     *  only on tap, touch gestures enabled. */
    val touchMode: Boolean get() = softkeyMode == "touch"
    var softkeyLeftCode: Int
        get() = sp.getInt("softkey_left_code", android.view.KeyEvent.KEYCODE_SOFT_LEFT)
        set(v) = sp.edit().putInt("softkey_left_code", v).apply()
    var softkeyRightCode: Int
        get() = sp.getInt("softkey_right_code", android.view.KeyEvent.KEYCODE_SOFT_RIGHT)
        set(v) = sp.edit().putInt("softkey_right_code", v).apply()

    // ---- quick replies ----
    /** Stored quick replies; null when never set, so defaults still apply. */
    val quickReplies: List<String>?
        get() {
            val raw = sp.getString("quick_replies", null) ?: return null
            return try {
                val arr = org.json.JSONArray(raw)
                (0 until arr.length()).map { arr.getString(it) }.filter { it.isNotBlank() }
            } catch (_: Exception) { null }
        }
    fun setQuickReplies(v: List<String>) {
        val arr = org.json.JSONArray()
        v.forEach { arr.put(it) }
        sp.edit().putString("quick_replies", arr.toString()).apply()
    }

    internal fun autoReplyClock(): AutoReplyClock.Sample {
        // Some API 23 ROMs do not expose boot_count. A process-unique fallback
        // is conservative: process death then cannot reuse a monotonic anchor.
        val boot = runCatching {
            android.provider.Settings.Global.getInt(appContext.contentResolver, "boot_count", -1)
        }.getOrNull()
        return AutoReplyClock.sample(System.currentTimeMillis(),
            android.os.SystemClock.elapsedRealtime(), boot)
    }

    // ---- auto-reply ----
    var arEnabled: Boolean
        get() = sp.getBoolean("ar_enabled", false)
        set(v) = sp.edit().putBoolean("ar_enabled", v).apply()
    /** "always" | "whitelist" | "blacklist" */
    var arMode: String
        get() = sp.getString("ar_mode", "always") ?: "always"
        set(v) = sp.edit().putString("ar_mode", v).apply()
    var arMessage: String
        get() = sp.getString("ar_message", "") ?: ""
        set(v) = sp.edit().putString("ar_message", v).apply()
    var arAlt1: String
        get() = sp.getString("ar_alt1", "") ?: ""
        set(v) = sp.edit().putString("ar_alt1", v).apply()
    var arAlt2: String
        get() = sp.getString("ar_alt2", "") ?: ""
        set(v) = sp.edit().putString("ar_alt2", v).apply()
    var arWhitelist: Set<String>
        get() = (sp.getString("ar_whitelist", "") ?: "")
            .split(",").map { it.trim() }.filter { it.isNotBlank() }.toSet()
        set(v) = sp.edit().putString("ar_whitelist", v.joinToString(",")).apply()
    var arBlacklist: Set<String>
        get() = (sp.getString("ar_blacklist", "") ?: "")
            .split(",").map { it.trim() }.filter { it.isNotBlank() }.toSet()
        set(v) = sp.edit().putString("ar_blacklist", v.joinToString(",")).apply()
    /** "once_conversation" | "interval" | "every" */
    var arFrequency: String
        get() = sp.getString("ar_frequency", "once_conversation") ?: "once_conversation"
        set(v) = sp.edit().putString("ar_frequency", v).apply()
    /** EditText preferences store strings; parse defensively. */
    var arIntervalValue: Int
        get() = (sp.getString("ar_interval_value", "1") ?: "1").trim().toIntOrNull() ?: 1
        set(v) = sp.edit().putString("ar_interval_value", v.toString()).apply()
    /** "minutes"|"hours"|"days"|"weeks"|"months" */
    var arIntervalUnit: String
        get() = sp.getString("ar_interval_unit", "hours") ?: "hours"
        set(v) = sp.edit().putString("ar_interval_unit", v).apply()
    var arDelaySeconds: Int
        get() = (sp.getString("ar_delay_seconds", "5") ?: "5").trim().toIntOrNull() ?: 5
        set(v) = sp.edit().putString("ar_delay_seconds", v.toString()).apply()
    var arSkipGroups: Boolean
        get() = sp.getBoolean("ar_skip_groups", true)
        set(v) = sp.edit().putBoolean("ar_skip_groups", v).apply()
    /** Scheduled windows as JSON: [{"s":"10:00","e":"14:00","d":[1,2],"m":"..."}]
     *  (d omitted = every day). */
    var arSchedulesJson: String
        get() = sp.getString("ar_schedules", "[]") ?: "[]"
        set(v) = sp.edit().putString("ar_schedules", v).apply()
    var arRotateIdx: Int
        get() = sp.getInt("ar_rotate_idx", 0)
        set(v) = sp.edit().putInt("ar_rotate_idx", v).apply()
    // Independent opt-in blocked-chat reply channel (no migration enables it).
    var arBlockedEnabled: Boolean
        get() = sp.getBoolean("ar_blocked_enabled", false)
        set(v) = sp.edit().putBoolean("ar_blocked_enabled", v).apply()
    var arBlockedMessage: String
        get() = sp.getString("ar_blocked_message", "") ?: ""
        set(v) = sp.edit().putString("ar_blocked_message", v).apply()
    var arBlockedFrequency: String
        get() = sp.getString("ar_blocked_frequency", "once_conversation") ?: "once_conversation"
        set(v) = sp.edit().putString("ar_blocked_frequency", v).apply()
    var arBlockedIntervalValue: Int
        get() = (sp.getString("ar_blocked_interval_value", "1") ?: "1").trim().toIntOrNull() ?: 1
        set(v) = sp.edit().putString("ar_blocked_interval_value", v.toString()).apply()
    var arBlockedIntervalUnit: String
        get() = sp.getString("ar_blocked_interval_unit", "hours") ?: "hours"
        set(v) = sp.edit().putString("ar_blocked_interval_unit", v).apply()
    var arBlockedDelaySeconds: Int
        get() = (sp.getString("ar_blocked_delay_seconds", "5") ?: "5").trim().toIntOrNull() ?: 5
        set(v) = sp.edit().putString("ar_blocked_delay_seconds", v.toString()).apply()
    var arBlockedShortCodes: Boolean
        get() = sp.getBoolean("ar_blocked_short_codes", false)
        set(v) = sp.edit().putBoolean("ar_blocked_short_codes", v).apply()

    // per-number bookkeeping, keyed by AutoReply.key(address)
    fun arLast(addrKey: String): Long = sp.getLong("ar_last_$addrKey", 0)
    fun setArLast(addrKey: String, t: Long) { sp.edit().putLong("ar_last_$addrKey", t).apply() }
    fun arConvReplied(addrKey: String): Boolean = sp.getBoolean("ar_conv_$addrKey", false)
    fun setArConvReplied(addrKey: String) { sp.edit().putBoolean("ar_conv_$addrKey", true).apply() }
    fun arOverrideOff(addrKey: String): Boolean = sp.getBoolean("ar_off_$addrKey", false)
    fun setArOverrideOff(addrKey: String, off: Boolean) {
        sp.edit().putBoolean("ar_off_$addrKey", off).apply()
    }
    fun arOverrideMsg(addrKey: String): String = sp.getString("ar_msg_$addrKey", "") ?: ""
    fun setArOverrideMsg(addrKey: String, msg: String) {
        sp.edit().putString("ar_msg_$addrKey", msg).apply()
    }

    /** Change both settings and collapse exact legacy aliases in one durable
     * preference transaction. Never leave a hidden old "Never" veto behind. */
    @Synchronized
    internal fun updateArOverride(address: String, off: Boolean, message: String): Boolean {
        val canonical = AutoReply.identity(address)
        if (canonical.isBlank()) return false
        val aliases = AutoReply.overrideKeys(this, address)
        val keys = aliases.flatMap { listOf("ar_off_$it", "ar_msg_$it") }.toSet()
        val before = sp.all.filterKeys { it in keys }
        val editor = sp.edit()
        keys.forEach { editor.remove(it) }
        if (off) editor.putBoolean("ar_off_$canonical", true)
        if (!off && message.isNotBlank()) editor.putString("ar_msg_$canonical", message)
        if (runCatching { editor.commit() }.getOrDefault(false)) return true
        // Android may have changed the process-local map even on disk failure.
        // Restore only these owned keys; never overwrite unrelated settings.
        val rollback = sp.edit()
        keys.forEach { rollback.remove(it) }
        before.forEach { (key, value) ->
            when (value) {
                is Boolean -> rollback.putBoolean(key, value)
                is String -> rollback.putString(key, value)
            }
        }
        runCatching { rollback.commit() }
        return false
    }

    // ---- contacts cache ----
    var contactsRefreshedAt: Long
        get() = sp.getLong("contacts_refreshed_at", 0)
        set(v) = sp.edit().putLong("contacts_refreshed_at", v).apply()

    companion object {
        private val draftGuard = Any()
        const val KEY_DB_REBUILT = "db_rebuilt"
        @Volatile private var instance: Prefs? = null
        fun get(context: Context): Prefs = instance ?: synchronized(this) {
            instance ?: Prefs(context.applicationContext).also { instance = it }
        }
    }
}

object ZoomSteps {
    /** Only 80%..120% (real 0.7..1.1). Anything else, from old
     *  installs or restored files, snaps to the nearest allowed step. */
    val ZOOM_VALUES = listOf("0.7", "0.8", "0.9", "1.0", "1.1")
    fun snapZoom(raw: String?): String {
        val v = raw?.toFloatOrNull() ?: return "0.9"
        return ZOOM_VALUES.minByOrNull { kotlin.math.abs(it.toFloat() - v) } ?: "0.9"
    }

}
