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
}
