package com.shomer.messages.util

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.platform.app.InstrumentationRegistry
import com.shomer.messages.data.ConversationEntity
import com.shomer.messages.data.MessageEntity
import com.shomer.messages.data.MsgStatus
import org.junit.Assert.*
import org.junit.Test

/** Real Android preferences and phone formatting, no Repo/send path or carrier work. */
class AutoReplyDecisionTest {
    private fun withPrefs(block: (Prefs) -> Unit) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "ar-test-${java.util.UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(ignored: String?, mode: Int): SharedPreferences =
                app.getSharedPreferences(name, Context.MODE_PRIVATE)
        }
        val prefs = Prefs(context)
        try { block(prefs) } finally { app.deleteSharedPreferences(name) }
    }

    private val sender = "+12125550100"
    private val chat = ConversationEntity(id = 1, convoKey = "test", addresses = sender)
    private fun incoming(body: String = "Hello", id: Long = 1) = MessageEntity(id = id,
        convoId = chat.id, address = sender, body = body, date = id, isMine = false, status = MsgStatus.RECEIVED)

    @Test fun channelRulesCannotAuthorizeEachOtherOrBypassVetoes() = withPrefs { p ->
        p.arEnabled = true
        p.arMessage = "normal"
        p.arBlockedMessage = "blocked"
        p.chatFilterMode = ChatFilter.BLACKLIST
        assertEquals("normal", AutoReply.decide(p, chat, incoming())?.text)
        assertNull(AutoReply.decide(p, chat, incoming(), blocked = true))
        assertEquals(AutoReply.EligibilityReason.CHANNEL_DISABLED, AutoReply.eligibilityReason(p, chat, incoming(), true))
        p.arEnabled = false
        p.arBlockedEnabled = true
        assertNull(AutoReply.decide(p, chat, incoming()))
        assertEquals("blocked", AutoReply.decide(p, chat, incoming(), blocked = true)?.text)
        assertTrue(p.updateArOverride(sender, true, ""))
        assertEquals(AutoReply.EligibilityReason.NEVER_OVERRIDE, AutoReply.eligibilityReason(p, chat, incoming(), true))
        assertNull(AutoReply.decide(p, chat, incoming(), blocked = true))
        assertTrue(p.updateArOverride(sender, false, ""))
        assertEquals(AutoReply.EligibilityReason.VERIFICATION,
            AutoReply.eligibilityReason(p, chat, incoming("Your verification code is 123456"), true))
        assertEquals(AutoReply.EligibilityReason.KEYWORD,
            AutoReply.eligibilityReason(p, chat, incoming().copy(blockedByKeyword = true), true))
        assertEquals(AutoReply.EligibilityReason.HIDDEN,
            AutoReply.eligibilityReason(p, chat.copy(hidden = true), incoming(), true))
        listOf(incoming("Your verification code is 123456"), incoming().copy(filterPass = true),
            incoming().copy(blockedByKeyword = true), incoming().copy(mmsIncomplete = true),
            incoming().copy(convoId = 2)).forEach {
            assertNull(AutoReply.decide(p, chat, it, blocked = true))
        }
    }

    @Test fun legacyAliasIsVisibleAndDefaultClearsEveryExactVeto() = withPrefs { p ->
        p.arEnabled = true
        p.arMessage = "default"
        val old = "+1 (212) 555-0100"
        p.sp.edit().putBoolean("ar_off_$old", true).putString("ar_msg_$old", "legacy").commit()
        assertTrue(AutoReply.overrideKeys(p, sender).contains(old))
        assertNull(AutoReply.decide(p, chat, incoming()))
        assertTrue(p.updateArOverride(sender, false, "chosen"))
        assertFalse(p.sp.contains("ar_off_$old"))
        assertFalse(p.sp.contains("ar_msg_$old"))
        assertEquals("chosen", AutoReply.decide(p, chat, incoming())?.text)
        assertTrue(p.updateArOverride(old, false, ""))
        assertEquals("default", AutoReply.decide(p, chat, incoming())?.text)
    }

    @Test fun durableReceiptIsChannelSpecificButAntiLoopAndSourceFenceAreShared() = withPrefs { p ->
        p.arEnabled = true
        p.arBlockedEnabled = true
        p.chatFilterMode = ChatFilter.BLACKLIST
        p.arMessage = "normal"
        p.arBlockedMessage = "blocked"
        val first = checkNotNull(AutoReply.decide(p, chat, incoming()))
        assertTrue(AutoReply.arm(p, first))
        assertNull(AutoReply.decide(p, chat, incoming(), blocked = true))
        assertTrue(AutoReply.recordAccepted(p, first))
        assertNull(AutoReply.decide(p, chat, incoming(id = 2)))
        assertNull(AutoReply.decide(p, chat, incoming(), blocked = true))
        assertNull(AutoReply.decide(p, chat, incoming(id = 2), blocked = true))
        // The normal once flag cannot become the blocked channel's receipt.
        assertTrue(p.sp.getBoolean("ar_conv_$sender", false))
        assertFalse(p.sp.getBoolean("ar_blocked_conv_$sender", false))
    }
}
