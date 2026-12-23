package com.shomer.messages.util

import org.junit.Assert.*
import org.junit.Test

class SettingsArchivePolicyTest {
    @Test fun validatesKnownTypedPreferencesAndBounds() {
        assertTrue(SettingsArchivePolicy.validates("theme", "system"))
        assertTrue(SettingsArchivePolicy.validates("accent", "coral"))
        assertTrue(SettingsArchivePolicy.validates("app_zoom", "1.5"))
        assertTrue(SettingsArchivePolicy.validates("vibrate", false))
        assertFalse(SettingsArchivePolicy.validates("theme", false))
        assertFalse(SettingsArchivePolicy.validates("app_zoom", "NaN"))
        assertFalse(SettingsArchivePolicy.validates("ui_scale", "9000"))
        assertFalse(SettingsArchivePolicy.validates("blocked_numbers", setOf("123", 4)))
        assertFalse(SettingsArchivePolicy.validates("mms_custom_ua", "header\r\nmore"))
    }

    @Test fun preservesPortablePerNumberOverridesButIgnoresTransientData() {
        assertEquals("b", SettingsArchivePolicy.type("ar_off_+123"))
        assertEquals("s", SettingsArchivePolicy.type("ar_msg_+123"))
        for (key in listOf("ar_last_+123", "ar_conv_+123", "draft_41", "chat_bg_41",
            "import_done", "softkey_left_code", "learned_own_numbers", "broadcast_copy_map")) {
            assertNull(key, SettingsArchivePolicy.type(key))
        }
    }
    @Test fun restoresAppearanceButCannotEnableBackgroundBehavior() {
        for (key in listOf("auto_delete_old", "auto_delete_keep", "bin_retention", "ar_enabled",
                "ar_schedules", "ar_msg_1", "ar_off_1", "request_read_reports", "respond_read_reports_opt_in",
                "delivery_reports", "auto_download_mms", "mms_client_profile")) {
            assertTrue(key, SettingsArchivePolicy.mustChooseOnDevice(key))
        }
        for (key in listOf("theme", "accent", "show_search_bar", "msg_text_size", "blocked_numbers")) {
            assertFalse(key, SettingsArchivePolicy.mustChooseOnDevice(key))
        }
    }

    @Test fun aFileNeverGetsAroundTheChatFilterPassword() {
        val keys = listOf("chat_filter_mode", "chat_whitelist", "chat_blacklist", "chat_filter_codes", "chat_filter_contacts")
        for (key in keys) {
            assertNotNull(key, SettingsArchivePolicy.type(key))
            assertTrue(key, SettingsArchivePolicy.behindChatFilterPassword(key, passwordSet = true))
            assertEquals(key, key == "chat_filter_mode", SettingsArchivePolicy.behindChatFilterPassword(key, passwordSet = false))
        }
        assertFalse(SettingsArchivePolicy.behindChatFilterPassword("theme", passwordSet = true))
        for (key in listOf("hash", "salt", "rounds", "fails", "wait")) assertNull(key, SettingsArchivePolicy.type(key))
    }
}
