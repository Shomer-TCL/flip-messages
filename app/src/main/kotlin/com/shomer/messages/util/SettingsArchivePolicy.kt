package com.shomer.messages.util

/** Portable preferences only. Recover installation state from the current device, not an archive. */
internal object SettingsArchivePolicy {
    class Invalid : IllegalArgumentException("Invalid settings values")
    private val booleans = setOf(
        "ar_enabled", "ar_blocked_enabled", "ar_blocked_short_codes", "ar_skip_groups", "chat_filter_codes", "chat_filter_contacts", "auto_delete_old", "auto_download_mms", "color_incoming",
        "delivery_reports", "group_member_colors", "notes_chat", "notif_persist", "request_read_reports",
        "respond_delivery", "respond_read_reports_opt_in", "save_to_sd", "send_on_left", "sent_colored",
        "show_reactions", "show_search_bar", "softkeys_focusable", "t9_contact_match", "unread_on_top",
        "vibrate", "voice_earpiece"
    )
    private val strings = setOf(
        "ar_alt1", "ar_alt2", "ar_blacklist", "ar_delay_seconds", "ar_interval_value", "ar_message",
        "ar_schedules", "ar_blocked_message", "ar_blocked_interval_value", "ar_blocked_delay_seconds", "ar_whitelist", "auto_delete_keep", "chat_bg_all", "dark_chat_bg", "default_tone",
        "incoming_color", "mms_custom_ua", "mms_custom_uaprof", "quick_replies", "sent_color"
    )
    private val enums = mapOf(
        "accent" to setOf("system", "shomer", "blue", "teal", "green", "orange", "red", "purple", "pink", "gray",
            "amber", "gold", "coral", "crimson", "rose", "violet", "indigo", "sky", "cyan", "mint",
            "lime", "olive", "brown", "slate"),
        "app_zoom" to setOf("0.7", "0.8", "0.9", "1.0", "1.1"),
        "ar_frequency" to setOf("every", "interval", "once_conversation"),
        "ar_blocked_frequency" to setOf("every", "interval", "once_conversation"),
        "ar_blocked_interval_unit" to setOf("days", "hours", "minutes", "months", "weeks"),
        "ar_interval_unit" to setOf("days", "hours", "minutes", "months", "weeks"),
        "ar_mode" to setOf("always", "blacklist", "whitelist"),
        "chat_filter_mode" to setOf("off", "whitelist", "blacklist"),
        "bin_retention" to setOf("0", "30", "7", "90"),
        "compose_max_lines" to setOf("2", "3", "4", "5", "6"),
        "default_group_mode" to setOf("broadcast", "group_mms"),
        "focus_stroke" to setOf("1", "2", "3", "5"),
        "image_compress" to setOf("large", "medium", "original", "small"),
        "layout_direction" to setOf("auto", "ltr", "rtl"),
        "list_density" to setOf("comfortable", "compact", "spacious"),
        "message_style" to setOf("accentbar", "blocks", "bubble", "lines", "outline", "plain", "round", "square"),
        "mms_client_profile" to setOf("aosp", "carrier", "custom", "off", "samsung"),
        "msg_text_size" to setOf("10", "12", "13", "14", "16", "18", "20", "23", "26", "30", "9"),
        "notif_clear_mode" to setOf("app", "conversation"),
        "notif_mode" to setOf("per_convo", "single"),
        "softkey_mode" to setOf("always", "auto", "never", "touch"),
        "theme" to setOf("black", "dark", "dusk", "forest", "graphite", "light", "linen", "midnight", "paper", "shomer", "system"),
        "thumb_max" to setOf("110", "160", "220"),
        "time_text_size" to setOf("10", "11", "12", "13", "15", "17", "7", "8", "9"),
        "ui_scale" to setOf("0.5", "0.55", "0.6", "0.65", "0.7", "0.75", "0.8", "0.85", "0.9", "1.0", "1.1", "1.15", "1.3", "1.5"),
        "vibrate_mode" to setOf("always", "never", "vibrate_only"),
        "vibrate_pattern" to setOf("default", "gentle", "heartbeat", "long", "off", "pulse", "three_short", "two_short"),
        "voice_format" to setOf("3gp", "amr", "m4a")
    )
    /** One entry can be a whole group, so these run longer than one number. */
    private val chatLists = setOf("chat_whitelist", "chat_blacklist")
    private val autoReplyListKey = Regex("ar_(off|msg)_[^\\p{Cntrl}]{1,180}")
    private val color = Regex("#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?")
    const val MAX_TEXT = 32_768
    const val MAX_KEYS = 4_096
    const val MAX_SET = 4_096

    fun type(key: String): String? = when {
        key in booleans -> "b"
        key == "blocked_numbers" || key in chatLists -> "ss"
        key in strings || key in enums || key in setOf("filter_mode", "sort_mode") -> "s"
        autoReplyListKey.matches(key) -> if (key.startsWith("ar_off_")) "b" else "s"
        else -> null
    }

    /** Backups may contain these values, but importing them is not consent
     * to delete old data, send automatic replies, or change carrier traffic. */
    fun mustChooseOnDevice(key: String): Boolean = key.startsWith("ar_") || key in setOf(
        "auto_delete_old", "auto_delete_keep", "bin_retention", "auto_download_mms",
        "delivery_reports", "request_read_reports", "respond_delivery", "respond_read_reports_opt_in",
        "mms_client_profile", "mms_custom_ua", "mms_custom_uaprof"
    )

    private val chatFilter = chatLists + setOf("chat_filter_mode", "chat_filter_codes", "chat_filter_contacts")

    /** With a password on the whitelist / blacklist settings a file changes none of them; without
     * one it may bring the lists, but never turns a mode on: that is done where the password is set. */
    fun behindChatFilterPassword(key: String, passwordSet: Boolean): Boolean =
        key in chatFilter && (passwordSet || key == "chat_filter_mode")

    fun validates(key: String, value: Any): Boolean = when (type(key)) {
        "b" -> value is Boolean
        "ss" -> value is Set<*> && value.size <= MAX_SET &&
            value.all { it is String && it.isNotBlank() && it.length <= (if (key in chatLists) 4_000 else 180) }
        "s" -> value is String && stringOk(key, value)
        else -> false
    }

    private fun stringOk(key: String, value: String): Boolean {
        if (value.length > MAX_TEXT) return false
        val number = { value.trim().toIntOrNull() }
        return when (key) {
            "app_zoom" -> value.toFloatOrNull()?.let { it.isFinite() && it in 0.5f..2f } == true
            "auto_delete_keep" -> number()?.let { it in 1..100_000 } == true
            "ar_interval_value", "ar_blocked_interval_value" -> value.isBlank() || number()?.let { it in 1..10_000 } == true
            // Read older settings archives without rejecting unrelated safe
            // preferences. Every ar_* key is protected from restore; the live
            // decision gate refuses a legacy delay outside the current bounds.
            "ar_delay_seconds" -> value.isBlank() || number()?.let { it in 0..86_400 } == true
            "ar_blocked_delay_seconds" -> number()?.let { it in 0..120 } == true
            "sent_color", "incoming_color" -> value in setOf("", "default", "accent", "same") || color.matches(value)
            "dark_chat_bg" -> value in setOf("", "default", "same", "accent") || color.matches(value)
            "chat_bg_all" -> value in setOf("", "default", "same", "accent") || color.matches(value)
            "default_tone" -> value.length <= 1_024 && (value.isEmpty() || value == "silent" || value.startsWith("content://") || value.startsWith("android.resource://"))
            "mms_custom_ua", "mms_custom_uaprof" -> value.length <= 2_048 && value.none { it == '\r' || it == '\n' || it == '\u0000' }
            else -> enums[key]?.contains(value) ?: (value.length <= 16_384)
        }
    }
}
